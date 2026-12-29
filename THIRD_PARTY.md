# TeraTTS for Android — компоненты и лицензии

- Приложение: форк Supertonic TTS (DevGitPit → davnozdu), GPL-3.0. Изменения TeraTTS — тоже GPL-3.0.
- Голосовая модель TeraTTSv2 (TeraSpace) — не входит в APK, скачивается при первом запуске
  с Hugging Face (TeraSpace/TeraTTSv2, зафиксированная версия). Права — у авторов модели.
- Голоса Supertonic 3 (Supertone, OpenRAIL-M) — скачиваются с Hugging Face при первом запуске.
- Разрешатель омографов silero-stress v1.5 (Silero Team, MIT) — app/src/main/assets/homosolver,
  сконвертирован в ONNX.
- Разрешатель омографов RUAccent turbo3.1 (ruaccent/accentuator, Den4ikAI, MIT) — по желанию
  (настройка «Омографы по RUAccent»), скачивается с выпуска models-ruaccent-v1 этого репозитория;
  модель сжата до 8 бит, словарь омографов и токенизатор — из пакета RUAccent.
- Ударения в словах, которых нет в словарях (с 3.25): сеть stress_small из RUAccent 2.0
  (ruaccent/accentuator-v2, Den4ikAI, MIT) — rust/models, внутри библиотеки; список слов с двумя чтениями
  (app/src/main/assets/stress/leave.txt) — из словарей RUAccent и silero-stress.
- Словари ударений автора форка — на основе RUAccent (MIT) / словаря Зализняка.
- Голос «Малёк Ванёк» (Tiny Vanya, region23/tiny-vanya v0.4.12; основан на tiny-voca, n4ze3m) — не входит
  в APK, скачивается при выборе с выпуска models-vanya-v1 этого репозитория (графы ONNX сжаты до 8 бит,
  таблица произношений). Код — Apache-2.0; веса и таблица ударений — лицензия Dialogs OpenRAIL: использовать
  можно, в том числе в продукте, с ограничениями её раздела 2 (они переходят ко всем, кому передаётся модель);
  тексты лицензий приложены к выпуску. Словарь «ё» — RUAccent (MIT).
- eSpeak NG 1.52.0 (GPL-3.0) — libespeak-ng.so, собирается из исходников при сборке APK
  (tools/vanya/build-espeak-android.sh); его русские данные скачиваются вместе с голосом «Малёк Ванёк».
- Шрифты PT Serif и PT Sans (ParaType, SIL Open Font License 1.1) — app/src/main/res/font, настройка
  «Встроенный шрифт» в «Аа»; текст лицензии — app/src/main/assets/licenses/PT-OFL.txt.
- Таблица форм слов для словарей без интернета (app/src/main/assets/dict/lemmas.bin, делает tools/gen_lemmas.py) — из словаря
  OpenCorpora (opencorpora.org, CC BY-SA 3.0; через pymorphy3, MIT), отобраны слова из списка wordfreq (CC BY-SA 4.0).
  Сама таблица — CC BY-SA 4.0.
- Быстрый Pocket: библиотеки ptts (Phonon, gradium-ai/xn-ptts) и xn (Laurent Mazare), MIT/Apache-2.0, с небольшими
  дополнениями — rust-pocketq/vendor.
