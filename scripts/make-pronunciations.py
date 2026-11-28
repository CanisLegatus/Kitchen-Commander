#!/usr/bin/env python3
"""Update the checked-in Russian pronunciation table using eSpeak NG 1.52.0."""
import argparse
import pathlib
import re
import subprocess

ROOT = pathlib.Path(__file__).resolve().parent.parent
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--espeak", default="espeak-ng")
parser.add_argument("--path", help="Directory containing espeak-ng-data")
args = parser.parse_args()
command = [args.espeak]
if args.path:
    command.append(f"--path={args.path}")
command += ["-q", "-v", "ru", "--ipa"]

sources = [
    ROOT / "shared/src/commonMain/kotlin/kitchen/Commander.kt",
    ROOT / "shared/src/commonMain/kotlin/kitchen/Timers.kt",
    ROOT / "shared/src/commonMain/kotlin/kitchen/RussianSpeech.kt",
    ROOT / "app/src/main/kotlin/kitchen/android/KitchenSession.kt",
    *sorted((ROOT / "app/src/main/assets/recipes").glob("*.json")),
]
extra_words = """
коммандер командер командир кухонный шеф таймер картофель картошка картошку овсянка гречка крупа курица курицу
курице куриную рыба рыбу лосось треска суп борщ бульон рис риса рису плов паста пасту соус соуса
подлива блин блины оладьи котлеты овощи овощам капуста капусту морковь свёкла свекла фасоль горох
пельмешки пельмешкам пельменям вареники хинкали манты макарон макаронам спагетти лапша яичница
яйцам яйцо яйца омлет хлеб тесто пицца пирог булочки печенье чай кофе молоко вода масло сахар
паста спагетти вермишель сосиски колбаса сосискам грудинка бутерброд брокколи шпинат кабачок
помидоры огурцы перец чеснок лук чечевица нут киноа кукуруза тыква говядина свинина индейка мясо
варится жарится кипит запрограммирован запущены запущен минута минуты минут минуту секунду секунды
секунд секунда час часа часов тише громче сколько осталось готовы поставь засеки запускай помощь
останови повтори подтверди подтверждаю продолжи приостанови перезапусти таймеры активны готовится
поставь убавь добавь пятое готовим следующий заверши закончили готовить готово двадцать тридцать
готова закипела закипело закипели термометр конфорка конфорку фольга духовка духовку
разогрей разогреть тушиться выпекаться обжарь помешивай переверни смешай всыпь посоли нарежь
баклажан баклажаны батат свинину баранина баранину фрикадельки форель креветки кальмары мидии
перловка булгур кус-кус кускус чиа сельдерей кинза базилик розмарин орегано петрушка укроп
шампиньоны грибы цветная баклажану грейпфрут авокадо баклажаны кабачки цукини патиссон
фетучини фузилли пенне равиоли тортилья панкейки сырники драники запеканка шарлотка
глазунья пашот всмятку вкрутую кокосовое оливковое растительное сливочное сметана
"""
words = set(re.findall(r"[а-яё]+", extra_words))
for source in sources:
    words.update(re.findall(r"[а-яё]+", source.read_text().lower()))
destination = ROOT / "app/src/main/assets/voice/ru-ipa.tsv"
with destination.open("w", encoding="utf-8") as table:
    table.write("# Russian word pronunciation IPA. Generated with eSpeak NG 1.52.0.\n")
    for word in sorted(words):
        ipa = subprocess.run([*command, word], check=True, capture_output=True, text=True).stdout.strip()
        ipa = " ".join(ipa.replace("\u200d", "").split())
        if ipa:
            table.write(f"{word}\t{ipa}\n")
