#!/usr/bin/env python3
"""Smoke-test the Compose UI and session service on a connected API 35 emulator."""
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

def text(value, timeout=40):
    def locate():
        return next((node for node in window().iter("node") if node.get("text") == value), None)
    return until(locate, timeout, repr(value))

def tap(value):
    a, b, c, d = map(int, re.findall(r"\d+", text(value).attrib["bounds"]))
    adb("shell", "input", "tap", str((a + c) // 2), str((b + d) // 2))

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
    adb("shell", "pm", "grant", package, "android.permission.RECORD_AUDIO")
    adb("shell", "pm", "grant", package, "android.permission.POST_NOTIFICATIONS")
    adb("shell", "wm", "dismiss-keyguard")
    adb("logcat", "-c")
    print(adb("shell", "am", "start", "-W", "-n", activity))
    text("Kitchen Commander")
    capture("kitchen-start.png")
    create("Pasta", "Секунды", 90)
    create("Dumplings", "Минуты", 10)
    tap("Начать сессию")
    until(foreground)
    text("Слушаю слово активации", timeout=75)
    assert "first response played=true" in adb("logcat", "-d", "-s", "KitchenCommander:I")
    capture("kitchen-screen.png")
    (output / "memory.txt").write_text(adb("shell", "dumpsys", "meminfo", package))
    adb("shell", "input", "keyevent", "KEYCODE_HOME")
    adb("shell", "input", "keyevent", "KEYCODE_SLEEP")
    try:
        until(foreground)
        until(lambda: "timer-" in adb("shell", "dumpsys", "notification"), timeout=110)
        assert foreground()
    finally:
        adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        adb("shell", "wm", "dismiss-keyguard")
    adb("shell", "am", "start", "-W", "-n", activity)
    tap("Завершить сессию")
    until(lambda: not foreground())
    text("Микрофон выключен")
    adb("shell", "am", "force-stop", package)
    adb("shell", "am", "start", "-W", "-n", activity)
    text("Dumplings")
    print("PASS: app, permissions, foreground microphone service, screen-off timer, and restored timer")
except Exception:
    try:
        capture("failure.png")
        (output / "failure-window.xml").write_bytes(ET.tostring(window(), encoding="utf-8"))
    except (ET.ParseError, OSError, subprocess.SubprocessError):
        pass
    raise
finally:
    (output / "logcat.txt").write_text(adb("logcat", "-d", timeout=30))
