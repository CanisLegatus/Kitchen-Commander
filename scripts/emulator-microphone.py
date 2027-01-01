#!/usr/bin/env python3
"""Send a test WAV to the loopback gRPC microphone of the CI Android emulator."""
import os
import pathlib
import sys
import tempfile
import time
import wave

import grpc
import grpc_tools
from grpc_tools import protoc

schema = pathlib.Path(os.environ["ANDROID_HOME"]) / "emulator" / "lib" / "emulator_controller.proto"
include = pathlib.Path(grpc_tools.__file__).with_name("_proto")

with tempfile.TemporaryDirectory() as generated:
    assert protoc.main(["protoc", f"-I{schema.parent}", f"-I{include}", f"--python_out={generated}",
                        f"--grpc_python_out={generated}", str(schema)]) == 0
    sys.path.insert(0, generated)
    from emulator_controller_pb2 import AudioFormat, AudioPacket
    from emulator_controller_pb2_grpc import EmulatorControllerStub

    with wave.open(sys.argv[1], "rb") as speech, grpc.insecure_channel("127.0.0.1:8554") as channel:
        assert speech.getnchannels() == 1 and speech.getsampwidth() == 2
        rate = speech.getframerate()
        frame_size = rate // 50
        audio_format = AudioFormat(samplingRate=rate, channels=AudioFormat.Mono, format=AudioFormat.AUD_FMT_S16)

        def packets():
            silence = bytes(frame_size * 2)
            deadline = time.monotonic()
            def paced(data):
                nonlocal deadline
                delay = deadline - time.monotonic()
                if delay > 0:
                    time.sleep(delay)
                deadline += len(data) / (rate * 2)
                return AudioPacket(format=audio_format, audio=data)
            for _ in range(20):
                yield paced(silence)
            while data := speech.readframes(frame_size):
                yield paced(data)
            for _ in range(60):
                yield paced(silence)

        grpc.channel_ready_future(channel).result(timeout=10)
        EmulatorControllerStub(channel).injectAudio(packets(), timeout=20)
