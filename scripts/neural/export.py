"""Export and independently verify the pinned Sentence Transformers pipeline."""
import argparse
import hashlib
import json
import re
import shutil
import time
from pathlib import Path

import numpy as np
import onnx
from onnx import helper, numpy_helper
import onnxruntime as ort
import torch
from onnxruntime.quantization import QuantType, quantize_dynamic
from sentence_transformers import SentenceTransformer


HERE = Path(__file__).resolve().parent
MAX_LENGTH = 64
CONTEXT_BONUS = 0.025


def normalize(text):
    return " ".join(re.sub(r"[^а-я0-9a-z ]", " ", text.lower().replace("ё", "е")).split())


def read_corpus():
    references = [line.split("\t") for line in (HERE / "references.tsv").read_text().splitlines()]
    recipes = sorted((HERE.parent.parent / "app/src/main/assets/recipes").glob("*.json"))
    replies = dict.fromkeys(
        normalize(reply)
        for path in recipes
        for step in json.loads(path.read_text())["steps"]
        for reply in step.get("replies", [])
    )
    references.extend(("NEXT", reply) for reply in replies)
    tuning, held_out = [], []
    for line in (HERE / "evaluation.tsv").read_text().splitlines():
        if line.startswith("#"):
            continue
        label, dev, test = line.split("\t")
        tuning.extend((label, phrase) for phrase in dev.split("|"))
        held_out.extend((label, phrase) for phrase in test.split("|"))
    texts = [{normalize(phrase) for _, phrase in group} for group in (references, tuning, held_out)]
    assert not any(left & right for i, left in enumerate(texts) for right in texts[i + 1:]), "Corpus overlap"
    return references, tuning, held_out


class Embedding(torch.nn.Module):
    def __init__(self, model):
        super().__init__()
        self.bert = model[0].auto_model

    def forward(self, input_ids, attention_mask):
        hidden = self.bert(input_ids=input_ids, attention_mask=attention_mask, return_dict=False)[0]
        return torch.nn.functional.normalize(hidden[:, 0], p=2, dim=1)


def quantize_embedding(source, output):
    """Keep the vocabulary int8 on disk and dequantize only the selected rows."""
    model = onnx.load(source)
    table, = [value for value in model.graph.initializer if list(value.dims) == [83828, 312]]
    values = numpy_helper.to_array(table)
    scale = np.maximum(np.max(np.abs(values), axis=1, keepdims=True) / 127, np.finfo(np.float32).tiny)
    quantized = np.rint(values / scale).clip(-127, 127).astype(np.int8)
    model.graph.initializer.remove(table)
    model.graph.initializer.extend([
        numpy_helper.from_array(quantized, name="word_embeddings_int8"),
        numpy_helper.from_array(scale, name="word_embeddings_scale"),
    ])
    nodes = list(model.graph.node)
    index, = [i for i, node in enumerate(nodes) if node.op_type == "Gather" and node.input[0] == table.name]
    lookup = nodes[index]
    indices = lookup.input[1]
    nodes[index:index + 1] = [
        helper.make_node("Gather", ["word_embeddings_int8", indices], ["word_rows_int8"], axis=0),
        helper.make_node("Gather", ["word_embeddings_scale", indices], ["word_rows_scale"], axis=0),
        helper.make_node("Cast", ["word_rows_int8"], ["word_rows_float"], to=onnx.TensorProto.FLOAT),
        helper.make_node("Mul", ["word_rows_float", "word_rows_scale"], list(lookup.output)),
    ]
    del model.graph.node[:]
    model.graph.node.extend(nodes)
    onnx.save(model, output)


def session(model):
    options = ort.SessionOptions()
    options.intra_op_num_threads = 2
    options.inter_op_num_threads = 1
    return ort.InferenceSession(str(model), sess_options=options, providers=["CPUExecutionProvider"])


def embed(runtime, tokenizer, phrases):
    outputs, timings = [], []
    for phrase in phrases:
        tokens = tokenizer(phrase, return_tensors="np", truncation=True, max_length=MAX_LENGTH)
        inputs = {key: tokens[key] for key in ("input_ids", "attention_mask")}
        start = time.perf_counter_ns()
        outputs.append(runtime.run(None, inputs)[0][0])
        timings.append((time.perf_counter_ns() - start) / 1e6)
    warm = timings[5:] if len(timings) > 5 else timings
    return np.stack(outputs), np.percentile(warm, [50, 95]).round(3).tolist()


def fit_directions(references, example_labels, ridge):
    names = np.array(sorted(set(example_labels)))
    center = references.mean(axis=0, dtype=np.float64)
    centered = references - center
    targets = np.asarray(np.array(example_labels)[:, None] == names, dtype=np.float64)
    weights = np.linalg.solve(centered.T @ centered + ridge * np.eye(centered.shape[1]), centered.T @ targets)
    weights /= np.linalg.norm(weights, axis=0, keepdims=True)
    return center, names, weights.astype(np.float32)


def rank(embeddings, references, example_labels, test_labels, directions, weight):
    center, names, vectors = directions
    similarities = embeddings @ references.T
    by_label = []
    for name in names:
        scores = np.sort(similarities[:, np.array(example_labels) == name], axis=1)
        by_label.append(scores[:, -1] * 0.8 + scores[:, -2:].mean(axis=1) * 0.2)
    scores = np.stack(by_label, axis=1)
    ranked = (1 - weight) * scores + weight * ((embeddings - center) @ vectors)
    for label in ("NEXT", "WAIT", "CONFIRM"):
        result = "NEXT" if label == "WAIT" else label
        ranked[np.array(test_labels) == label, names == result] += CONTEXT_BONUS
    ordering = ranked.argsort(axis=1)
    rows = np.arange(len(scores))
    best, second = ordering[:, -1], ordering[:, -2]
    return names[best], scores[rows, best], ranked[rows, best] - ranked[rows, second]


NEGATION = re.compile(r"(?:^| )(?:не|нет|нельзя|никогда|ни|сказал[аи]?|говорил[аи]?|попросил[аи]?|якобы|цитата)(?= |$)")


def predictions(candidates, phrases, threshold, margin):
    kinds, scores, margins = candidates
    accepted = (scores >= threshold) & (margins >= margin)
    accepted &= [not NEGATION.search(phrase) or kind == "WAIT" for phrase, kind in zip(phrases, kinds)]
    return np.where(accepted, kinds, "UNKNOWN")


def summarize(predicted, expected):
    expected = np.array(expected)
    known = expected != "UNKNOWN"
    return {
        "correct": int((predicted == expected).sum()),
        "misses": int(((predicted == "UNKNOWN") & known).sum()),
        "incorrect_intent": int(((predicted != "UNKNOWN") & known & (predicted != expected)).sum()),
        "false_activations": int(((predicted != "UNKNOWN") & ~known).sum()),
        "total": len(expected),
    }


def calibrate(reference, example_labels, vectors, phrases, expected):
    best = None
    for ridge in (0.01, 0.05, 0.15, 0.4, 1.0):
        directions = fit_directions(reference, example_labels, ridge)
        for weight in (0.0, 0.3, 0.6, 0.85):
            candidates = rank(vectors, reference, example_labels, expected, directions, weight)
            for score in range(62, 89, 2):
                for step in range(1, 19):
                    threshold, margin = score / 100, step / 200
                    stats = summarize(predictions(candidates, phrases, threshold, margin), expected)
                    loss = (stats["false_activations"] * 8 + stats["incorrect_intent"] * 3 + stats["misses"],
                            stats["false_activations"], stats["incorrect_intent"], stats["misses"])
                    if best is None or loss < best[0]:
                        best = loss, ridge, weight, threshold, margin
    return best[1:]


def sha256(path):
    return hashlib.file_digest(path.open("rb"), "sha256").hexdigest()


def main(args):
    torch.set_num_threads(2)
    reference, tuning, held_out = read_corpus()
    source, output = args.source, args.output
    assets = output / "assets/neural"
    assets.mkdir(parents=True)
    model = SentenceTransformer(str(source), local_files_only=True, model_kwargs={"attn_implementation": "eager"})
    assert [module.__class__.__name__ for module in model] == ["Transformer", "Pooling", "Normalize"]
    assert model[1].get_pooling_mode_str() == "cls"
    model.max_seq_length = MAX_LENGTH
    model.eval()
    tokenizer = model.tokenizer
    vocab = (source / "vocab.txt").read_text().splitlines()
    assert all(tokenizer.convert_tokens_to_ids(word) == i for i, word in enumerate(vocab))

    example = tokenizer("поставь таймер", return_tensors="pt")
    fp_path, int_path = output / "float32.onnx", assets / "intent.onnx"
    torch.onnx.export(
        Embedding(model).eval(), (example["input_ids"], example["attention_mask"]), str(fp_path),
        input_names=["input_ids", "attention_mask"], output_names=["embedding"], opset_version=17,
        dynamic_axes={"input_ids": {0: "batch", 1: "tokens"}, "attention_mask": {0: "batch", 1: "tokens"},
                      "embedding": {0: "batch"}}, dynamo=False,
    )
    onnx.checker.check_model(fp_path)
    embedding_path = output / "embedding-int8.onnx"
    quantize_embedding(fp_path, embedding_path)
    quantize_dynamic(str(embedding_path), str(int_path), op_types_to_quantize=["MatMul"],
                     weight_type=QuantType.QInt8,
                     extra_options={"MatMulConstBOnly": True})
    embedding_path.unlink()
    onnx.checker.check_model(int_path)
    initializers = onnx.load(int_path).graph.initializer
    assert any(data.data_type == onnx.TensorProto.INT8 and list(data.dims) == [83828, 312] for data in initializers)
    assert int_path.stat().st_size < 36_000_000

    all_rows = reference + tuning + held_out
    phrases = [normalize(phrase) for _, phrase in all_rows]
    labels = [label for label, _ in all_rows]
    fp = session(fp_path)
    quantized = session(int_path)
    baseline = model.encode(phrases, batch_size=32, convert_to_numpy=True, show_progress_bar=False)
    float_vectors, float_ms = embed(fp, tokenizer, phrases)
    int_vectors, int_ms = embed(quantized, tokenizer, phrases)
    np.testing.assert_allclose(float_vectors, baseline, atol=2e-5, rtol=1e-4)
    np.testing.assert_allclose(np.linalg.norm(int_vectors, axis=1), 1, atol=1e-5)
    match = np.sum(int_vectors * baseline, axis=1)
    assert match.min() > 0.96 and np.median(match) > 0.99
    padded = tokenizer(phrases[:12], return_tensors="np", padding=True, truncation=True, max_length=MAX_LENGTH)
    float_padded = fp.run(None, {key: padded[key] for key in ("input_ids", "attention_mask")})[0]
    np.testing.assert_allclose(float_padded, baseline[:12], atol=2e-5, rtol=1e-4)

    ref_end, dev_end = len(reference), len(reference) + len(tuning)
    if args.calibrate:
        ridge, weight, threshold, margin = calibrate(
            int_vectors[:ref_end], labels[:ref_end], int_vectors[ref_end:dev_end],
            phrases[ref_end:dev_end], labels[ref_end:dev_end],
        )
    else:
        pinned = json.loads((HERE / "calibration.json").read_text())
        ridge, weight, threshold, margin = (pinned[key] for key in ("ridge", "direction_weight", "cosine", "margin"))
    int_directions = fit_directions(int_vectors[:ref_end], labels[:ref_end], ridge)
    report = {
        "source_revision": args.revision,
        "source_sha256": sha256(source / "model.safetensors"),
        "model_sha256": sha256(int_path),
        "model_bytes": int_path.stat().st_size,
        "fp32_bytes": fp_path.stat().st_size,
        "references": ref_end,
        "tuning": len(tuning),
        "held_out": len(held_out),
        "calibration": {"ridge": ridge, "direction_weight": weight, "cosine": threshold, "margin": margin},
        "minimum_int8_cosine": float(match.min()),
        "median_int8_cosine": float(np.median(match)),
        "fp32_max_absolute_error": float(np.abs(float_vectors - baseline).max()),
        "fp32_p50_p95_ms": float_ms,
        "int8_p50_p95_ms": int_ms,
    }
    for dtype, vectors in [("fp32", float_vectors), ("int8", int_vectors)]:
        directions = fit_directions(vectors[:ref_end], labels[:ref_end], ridge)
        candidates = rank(vectors[dev_end:], vectors[:ref_end], labels[:ref_end], labels[dev_end:], directions, weight)
        report[dtype] = summarize(predictions(candidates, phrases[dev_end:], threshold, margin), labels[dev_end:])
    assert report["int8"]["correct"] >= report["fp32"]["correct"] - len(held_out) * 0.05

    shutil.copyfile(source / "vocab.txt", assets / "vocab.txt")
    with (assets / "prototypes.tsv").open("w") as table:
        for label, vector in zip(labels[:ref_end], int_vectors[:ref_end]):
            table.write(label + "\t" + ",".join(format(value, ".9g") for value in vector) + "\n")
    center, names, directions = int_directions
    with (assets / "directions.tsv").open("w") as table:
        table.write("CENTER\t" + ",".join(format(value, ".9g") for value in center) + "\n")
        for label, vector in zip(names, directions.T):
            table.write(label + "\t" + ",".join(format(value, ".9g") for value in vector) + "\n")
    (assets / "model.properties").write_text(f"{args.revision}\n{int_path.stat().st_size}\n{threshold}\n{margin}\n{weight}\n")
    with (output / "held-out.tsv").open("w") as table:
        for label, phrase, vector in zip(labels[dev_end:], phrases[dev_end:], int_vectors[dev_end:]):
            table.write(f"{label}\t{phrase}\t" + ",".join(format(value, ".9g") for value in vector) + "\n")
    scenarios = ["макароны на две минуты", "накинь пельмешкам пару минут", "добавь им минутку",
                 "все управился", "не готово", "отмени таймер", "отмени таймер на рис",
                 "отмени таймер для риса", "отмени рис", "отмени таймер пельмени", "отмени все таймеры",
                 "подтверждаю"]
    scenario_vectors, _ = embed(quantized, tokenizer, scenarios)
    with (output / "scenarios.tsv").open("w") as table:
        for phrase, vector in zip(scenarios, scenario_vectors):
            table.write(phrase + "\t" + ",".join(format(value, ".9g") for value in vector) + "\n")
    with (output / "tokenizer.tsv").open("w") as table:
        for phrase in phrases + ["абракадабр" * 12, "пельмени " * 80]:
            ids = tokenizer(normalize(phrase), truncation=True, max_length=MAX_LENGTH)["input_ids"]
            table.write(phrase + "\t" + ",".join(map(str, ids)) + "\n")
    (output / "model-report.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("revision")
    parser.add_argument("--calibrate", action="store_true", help="Repeat the grid search on the tuning split")
    main(parser.parse_args())
