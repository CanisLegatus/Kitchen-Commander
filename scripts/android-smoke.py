#!/usr/bin/env python3
"""Smoke-test the Compose UI and session service on a connected API 35 emulator."""
import os
import pathlib
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

package = "io.github.canislegatus.kitchencommander"
activity = f"{package}/kitchen.android.MainActivity"
output = pathlib.Path(sys.argv[2])
output.mkdir(parents=True, exist_ok=True)
inject_audio = os.environ.get("KC_EMULATOR_AUDIO") == "1"
soak_minutes = max(0, min(60, int(os.environ.get("KC_EMULATOR_SOAK_MINUTES", "0"))))

def voice_events(fragment):
    return adb("logcat", "-d", "-s", "KitchenCommander:D").count(fragment)

def command_and_resume(index, require_timer=True):
    for attempt in range(2):
        started = voice_events("Voice command started a timer with the screen off")
        completed = voice_events("Voice response finished")
        resumed = voice_events("Voice capture resumed")
        signal = voice_events("Voice PCM signal available while locked")
        inject(index)
        try:
            if require_timer:
                until(lambda: voice_events("Voice command started a timer with the screen off") > started,
                      timeout=20, description=f"new timer from fixture {index} while locked")
            else:
                until(lambda: voice_events("Voice response finished") > completed,
                      timeout=20, description="wake response while locked")
        except RuntimeError:
            # Emulator gRPC can report success when the virtual audio HAL actually
            # returned zero PCM (TinyalsaSource read errors). Never retry a received
            # utterance: it must work on its first recognition attempt. Only retry
            # after app reports transport recovery, once, and still require a result.
            if attempt or voice_events("Voice PCM signal available while locked") > signal:
                raise
            until(lambda: voice_events("Voice capture resumed") > resumed,
                  timeout=40, description="recovery after zero PCM from virtual input")
            print("Virtual input delivered no nonzero PCM; retrying only after recorder recovery", flush=True)
            continue
        until(lambda: voice_events("Voice response finished") > completed, timeout=60, description="voice response completed")
        until(lambda: voice_events("Voice capture resumed") > resumed, timeout=30, description="microphone frames after response")
        assert foreground()
        return


def inject(index):
    subprocess.run([sys.executable, "scripts/emulator-microphone.py",
                    f".cache/voice/smoke-audio/sample-{index}.wav"], check=True, timeout=35)

def adb(*args, timeout=30):
    return subprocess.check_output(["adb", *args], text=True, timeout=timeout)

def window():
    adb("shell", "uiautomator", "dump", "/sdcard/kc-window.xml")
    return ET.fromstring(adb("shell", "cat", "/sdcard/kc-window.xml"))

def until(get, timeout=50, description="Android condition"):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        try:
            result = get()
            if result is not None and result is not False:
                return result
        except (subprocess.SubprocessError, ET.ParseError):
            pass
        time.sleep(1)
    raise RuntimeError(f"Timed out waiting for {description}")

def tap_node(node):
    a, b, c, d = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    adb("shell", "input", "tap", str((a + c) // 2), str((b + d) // 2))

def text(value, timeout=40, prefix=False):
    def locate():
        nodes = list(window().iter("node"))
        if any(node.get("text") == "Quickstep isn't responding" for node in nodes):
            dismiss = next((node for node in nodes if node.get("package") == "android"
                            and node.get("text") == "Close app"), None)
            if dismiss is not None:
                tap_node(dismiss)
            return None
        for node in nodes:
            label = node.get("text") or ""
            matches = label.startswith(value) if prefix else label == value
            if matches and node.get("package") == package:
                return node
        return None
    return until(locate, timeout, repr(value))

def tap(value):
    tap_node(text(value))

def scroll_to(value):
    dimensions = list(re.finditer(r"(\d+)x(\d+)", adb("shell", "wm", "size")))[-1]
    width, height = map(int, dimensions.groups())
    for _ in range(6):
        node = next((item for item in window().iter("node")
                     if item.get("package") == package and item.get("text") == value), None)
        if node is not None:
            return node
        adb("shell", "input", "swipe", str(width // 2), str(height * 3 // 4),
            str(width // 2), str(height * 2 // 5), "350")
    raise RuntimeError(f"Settings field not found: {value!r}")

def type_text(value):
    adb("shell", "input", "text", value)

def create(name, field, duration):
    tap("Добавить таймер")
    tap("Название")
    type_text(name)
    tap(field)
    type_text(str(duration))
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap("Запустить")
    text(name)

def foreground():
    return "isForeground=true" in adb("shell", "dumpsys", "activity", "services", package)

def capture(file):
    (output / file).write_bytes(subprocess.check_output(["adb", "exec-out", "screencap", "-p"], timeout=20))

try:
    adb("install", "-r", sys.argv[1], timeout=120)
    adb("shell", "pm", "clear", package)
    adb("shell", "run-as", package, "mkdir", "-p", "shared_prefs")
    subprocess.run(["adb", "shell", "run-as", package, "tee", "shared_prefs/settings.xml"],
                   input='<map><float name="pitch" value="0.9"/><float name="speed" value="0.6"/></map>',
                   text=True, check=True, stdout=subprocess.DEVNULL, timeout=20)
    adb("shell", "pm", "grant", package, "android.permission.RECORD_AUDIO")
    adb("shell", "pm", "grant", package, "android.permission.POST_NOTIFICATIONS")
    adb("shell", "wm", "dismiss-keyguard")
    adb("logcat", "-c")
    print(adb("shell", "am", "start", "-W", "-n", activity))
    text("Kitchen Commander")
    capture("kitchen-start.png")
    tap("Настройки")
    tap("Голосовые команды")
    text("Запуск таймеров")
    tap("Назад к настройкам")
    if inject_audio:
        tap("Проверить слово")
        text("Произнеси «Коммандер».", timeout=75)
        assert foreground()
        inject(3)
        text("Слово распознано", prefix=True)
        until(lambda: not foreground())
        print("PASS: wake-word test recognized the injected phrase")
    tap("Кухня")
    create("Pasta", "Секунды", 90)
    create("Dumplings", "Минуты", max(10, soak_minutes + 10))
    tap("Начать сессию")
    until(foreground)
    text("Слушаю слово активации", timeout=75)
    voice_log = adb("logcat", "-d", "-s", "KitchenCommander:I")
    assert "first response played=true" in voice_log
    assert "Voice pitch applied: 0.9" in voice_log
    until(lambda: "RuBERT ONNX session ready" in adb("logcat", "-d", "-s", "KitchenCommander:I"),
          description="the RuBERT ONNX session in Hybrid")
    print("PASS: Android loaded the RuBERT ONNX session in Hybrid")
    capture("kitchen-screen.png")
    (output / "memory.txt").write_text(adb("shell", "dumpsys", "meminfo", package))
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
    try:
        until(foreground)
        until(
            lambda: "Microphone PCM frame received with screen off" in adb("logcat", "-d", "-s", "KitchenCommander:I"),
            timeout=25, description="PCM frames from the microphone with the display off",
        )
        if inject_audio:
            # Each received command must succeed first try. An unreceived emulator packet stream
            # may be repeated once only after the actual zero-PCM recovery.
            command_and_resume(0)
            command_and_resume(1)
            print("PASS: two independent commands and resumption after each TTS while locked")
            end_soak = time.monotonic() + 60 * soak_minutes
            while time.monotonic() < end_soak:
                time.sleep(min(60, max(0, end_soak - time.monotonic())))
                command_and_resume(3, require_timer=False)
        until(lambda: package in adb("shell", "dumpsys", "notification") and
              "timer-" in adb("shell", "dumpsys", "notification"), timeout=110,
              description="timer notification in locked background")
        assert foreground()
    finally:
        adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        adb("shell", "wm", "dismiss-keyguard")
    adb("shell", "am", "start", "-W", "-n", activity)
    if inject_audio:
        if soak_minutes < 8:
            text("Пельмени")
        print("PASS: voice commands created independent timers with the screen off")
    tap("Завершить сессию")
    until(lambda: not foreground())
    text("Микрофон выключен")
    adb("shell", "am", "force-stop", package)
    adb("shell", "am", "start", "-W", "-n", activity)
    text("Dumplings")
    print("PASS: command guide, foreground microphone recording with the display off, and restored timer")
    tap("Настройки")
    tap_node(scroll_to("Проверить фразу"))
    type_text("conversation")
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap_node(scroll_to("Сравнить движки"))
    def neural_result():
        return any((node.get("text") or "").startswith("BERT · ") and node.get("text") != "BERT · —"
                   for node in window().iter("node") if node.get("package") == package)
    # The results are below the input button in the settings scroll area.
    dimensions = list(re.finditer(r"(\d+)x(\d+)", adb("shell", "wm", "size")))[-1]
    width, height = map(int, dimensions.groups())
    adb("shell", "input", "swipe", str(width // 2), str(height * 3 // 4),
        str(width // 2), str(height // 2), "350")
    until(neural_result, description="an inference result from the text diagnostic")
    print("PASS: Android ran RuBERT inference from the text diagnostic")
except Exception:
    try:
        capture("failure.png")
        (output / "failure-window.xml").write_bytes(ET.tostring(window(), encoding="utf-8"))
    except (ET.ParseError, OSError, subprocess.SubprocessError):
        pass
    raise
finally:
    (output / "logcat.txt").write_text(adb("logcat", "-d", timeout=30))
