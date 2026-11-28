# Neural intent evaluation

Version 0.2.1 uses 250 Russian reference utterances, including built-in recipe replies. The evaluation corpus contains 350 other utterances. The export uses 120 to select thresholds and scoring weights. The remaining 230 are reserved for evaluation. The script checks that normalized phrases do not overlap. The split includes conversational commands, ASR spellings, ambiguous requests, negations and unrelated speech. [Evaluation corpus](../scripts/neural/evaluation.tsv).

The classifier ranks each intent using the two nearest cosine matches and a regularized contrast direction fitted to the reference embeddings. Context gives a small boost to confirmations and expected recipe replies. The selected thresholds require a nearest-reference cosine score of at least 0.82 and a margin of 0.035 in the combined ranking. The grid search penalizes accepting unrelated speech eight times as much as a missed command. The scores describe similarity and ranking. The release pins the parameters selected on the Linux test host so rebuilds retain the same thresholds and ranking weights. The exporter can repeat the tuning search with `--calibrate`. [Release parameters](../scripts/neural/calibration.json).

## Independent text benchmark

The JVM test routes 230 transcripts through the same Kotlin controller as the Android app, using vectors produced by the exported INT8 graph. Of those phrases, 200 carry a command and 30 are unrelated fragments or negated commands. The harness adds the wake cue to every phrase to test rejection even after activation. It sets up timers and supplies the expected recipe or cancellation context for the corresponding command groups.

| Measure | Classic | Hybrid | BERT Only |
| --- | ---: | ---: | ---: |
| Correct intention, including unrelated speech | 50/230 | 117/230 | 116/230 |
| Executed expected action type | 10/200 | 77/200 | 75/200 |
| Unrecognized command | 159/200 | 107/200 | 113/200 |
| Executed wrong action type | 13/200 | 6/200 | 1/200 |
| False action on unrelated or negated phrase | 3/30 | 0/30 | 0/30 |
| Clarification or confirmation request | 0/230 | 15/230 | 16/230 |
| BERT invocations | 0/230 | 217/230 | 230/230 |

“Executed expected action type” checks the dispatched operation. Separate scenarios assert exact duration and target for colloquial extensions, pronouns and the original timer syntax. They also check that a negation leaves the recipe step unchanged and that a positive reply advances it. The main corpus emphasizes paraphrases and difficult cases. These rates describe this corpus, and the counts expose substantial remaining gaps in intent recognition.

## Model and package

| Measure | FP32 | INT8 |
| --- | ---: | ---: |
| Held-out correct classification before Kotlin argument checks | 132/230 | 125/230 |
| ONNX model size | 116,468,970 B | 31,511,602 B |
| Warm inference p50 / p95 on Linux x86_64 | 0.856 / 1.089 ms | 0.451 / 0.623 ms |

The maximum absolute FP32 difference from Sentence Transformers was 0.00000054. The INT8 cosine similarity to the Python reference embeddings was 0.9935 minimum and 0.9953 median across all test and reference phrases. The Linux timing used an AMD Ryzen 7 5700U, two ONNX intra-op threads and short commands. It measures the ONNX session and excludes speech processing and UI.

The locally signed ARM64 package is about 133.2 MB, approximately 32.6 MB larger than 0.1.3. It contains one shared ONNX Runtime library. Tests cover export parity, tokenizer parity, voice-to-command with real Sherpa and synthetic audio, command routing, and signed package checks. Microphone acoustics, energy use and latency on physical Android hardware remain unmeasured. [Reproduction instructions](build.md).
