# Hexagon HTP: результат эксперимента (OnePlus 15)

**Какой APK установить:** для Galaxy S24 Ultra — `ryadom-sm8650.apk`, для OnePlus 15 — `ryadom-sm8850.apk`. Если SoC неизвестна, подойдёт `ryadom-universal.apk`: Nemotron на GPU, без QNN и AOT-графов. Каждый специализированный APK содержит один FP16 AOT-граф и одну пару Skel/Stub. Если `Build.SOC_MODEL` не совпадает с целью APK, приложение сразу использует GPU; при ошибке HTP повторяет шаг на GPU. Ниже история экспериментов: «обычный APK» в прежних замерах относится к сборке того раунда.

## Раздельные APK: размер, паритет и проверка на устройстве

Чистые debug-сборки, десятичные байты. Размер старого APK с двумя графами — 1 195 412 106 Б. Содержимое ZIP и манифесты всех пяти вариантов проверены: ни в одном нет разрешения INTERNET, в universal нет Qualcomm-библиотек и HTP-графов. Скрипт печатает SHA-256 каждого готового файла.

| APK | HTP | Размер, Б | Кадры на эмуляторе | Совпадение активного набора | Бинарных решений |
|---|---|---:|---:|---:|---:|
| universal | — | 771 495 069 | — | — | — |
| SM8550 | v73 | 969 388 204 | 22 040 | 99,9773 % | 99,9972 % |
| SM8650 | v75 | 969 407 304 | 22 040 | 99,9773 % | 99,9972 % |
| SM8750 | v79 | 952 171 824 | 22 040 | 99,9773 % | 99,9972 % |
| SM8850 | v81 | 959 623 128 | 124 608 | 99,9711 % | 99,9964 % |

Эталон — сохранённые FP32 CPU логиты, порог >0 для восьми слотов; сравниваем валидные строки тех же входов (open-loop, не DER на размеченной речи). Для v73/v75/v79 взяли четвёртый и предпоследний шаг восьми диалогов — по 16 шагов, относительный DER 0,031 %, MAE 0,1043. v81 — исходная выборка 100 шагов восьми диалогов. Для неизменившихся v75 и v81 дополнительно повторили шаг 0003 на финальных графах: выход каждого побайтово совпал с его сохранённым выходом. Хостовая совместимость не подтверждает работу прошивки конкретного телефона.

**OnePlus 15, SM8850, бюджет из #30.** Тот же публичный WAV Golos, GigaAM-v4, по 120 с. Оба прогона instrumentation прошли; устройство было на AC, поэтому энергопотребление не сравниваем.

| Установленный APK | FULL | Потерянные блоки | Ошибки движков | Конечный RTF |
|---|---:|---:|---:|---:|
| universal | 120/120 с | 0 | 0 | 0,581 |
| sm8850 | 120/120 с | 0 | 0 | 0,721 |

Предохранитель проверили на том же OnePlus: с APK для **SM8650** короткий прогон загрузил **GPU** (2755 мс), с APK **SM8850** — **NPU** (596 мс). Оба прошли. После всех замеров `stay_on_while_plugged_in` вернули в `0`. Galaxy S24 Ultra на устройстве не проверяли.

**Можно ли обойтись одним APK с JIT?** На SM8850 кеш пережил перезапуск процесса. В отдельной локальной instrumentation-сборке без AOT (LiteRT 2.4.1, QAIRT 2.53.0) открыли исходный FP16-файл с ускорителем NPU, без CPU fallback, через `Environment.create(ctx, options, true)`. Первый запуск занял **151 771 мс**, после `am force-stop` тот же файл открылся за **588 мс**. В приватном Android cache появился скомпилированный `.tflite` (~209 МиБ). Кеш может быть очищен системой; изменение модели, опций, сборки Android или версии плагина может потребовать перекомпиляции ([LiteRT: NPU compilation cache](https://developers.google.com/edge/litert/next/npu)).

Для JIT на этих четырёх архитектурах в экспериментальном APK QNN, compiler и dispatch вместе занимают **67,18 МБ в ZIP / 190,01 МБ распакованными**. Из них HtpPrepare — 39,58 МБ в ZIP. Полный экспериментальный APK без AOT — 798 071 123 Б: **+26,58 МБ** к universal, а не +67,18, поскольку отличаются версия LiteRT и упаковка остальных native-библиотек. JIT можно вынести с пути запуска, оставив GPU до готовности кеша, но одновременную компиляцию с работающим FULL и её влияние на звук, нагрев и память не измеряли. На неизвестном Snapdragon всё равно нужны поддерживаемая ревизия HTP и соответствующие Skel/Stub. В распространяемые APK JIT не добавляли.

## Путь и фактическое исполнение

* Не меняли модель, кеш, размер шага (720 мс), входы и выходы, веса или квантование. Граф A — GPU FP32, граф B — LiteRT CompiledModel `NPU`, исходный `nemotron3_diar_encoder_low_latency_fp16.tflite` (T=541). ASR остаётся GigaAM-v4 int8 на ORT CPU. Поэтому WER/CER ASR не переизмерялись.
* LiteRT 2.4.1 + отдельные `litert-gpu` и `litert-npu-runtime-qualcomm`, QAIRT 2.53.0. Установленный на устройство APK содержит `libQnnHtp.so`, `libQnnSystem.so`, `libQnnHtpV81{Stub,Skel}.so`, compiler plugin и dispatch. Без отдельного `litert-gpu` первая попытка упала на компиляции графа A (`GPU accelerator could not be loaded and registered`). С ним ошибка устранена.
* Android 17/API 37, SM8850. Лог LiteRT нашёл `qnn_partition_0`; QAIRT сообщил архитектуру 81, `hexnn_ver_v2.53.0` и многократно `QnnGraph_execute done. status 0x0` (186 успешных исполнений в длительном тесте). То есть это не просто загрузка library и не CPU-only fallback. Доля исходных TFLite ops в NPU partition отдельно не измерена. Есть предупреждения о версии QNN API 2.42.0 вместо 2.41.0 и backend 5.53.0 вместо 5.52.0, хотя исполнения успешны.
* JIT — кратчайший путь без конверсии графа. AOT-компиляцию не проверили (загрузка host wheel с `files.pythonhosted.org` несколько раз прерывалась TCP reset; позднее найден локальный host LiteRT для CPU-референса, но не AOT-артефакт). GigaAM QNN EP не пробовали: для нынешнего динамически квантованного step-графа потребуется отдельный QDQ/FP16 экспорт и WER/CER проверка; это больше работы, чем уже готовый LiteRT-граф B.
* Включение только в экспериментальной сборке и только `Build.SOC_MODEL == SM8850`; при ошибке инициализации HTP пробуем GPU. На других SoC выбирается GPU, Pixel не трогали. GPU-путь экспериментальной сборки также проверен на OnePlus (отдельный диагностический запуск 30 с успешен). После ошибки во время инференса сохраняется штатная логика pipeline; бюджет FULL не ослабляли.

## Численная сверка

Публичная запись — первые 30 с последовательной склейки файлов `crowd-*.wav` из `golos-quick` (в лексикографическом порядке, mono PCM16 16 кГц; после каждого файла 200 мс нулей). Один и тот же WAV на хосте и телефоне. На хосте — LiteRT 2.4.1 Interpreter/XNNPACK (2 потока), тот же Kotlin frontend/stream cache в JVM из host Nemotron evaluator соседнего int8-эксперимента (исходники frontend/cache/diarizer побайтово совпадают); на устройстве — существующий `DiarizationDiagnosticTest`, 100 мс пакеты. Хостовый референс рассчитан после первичного JIT smoke, а не до него: численная сверка HTP невозможна на x86 без исполнения на устройстве. Логиты сопоставлены по всем 2999 кадрам × 8 слотов, порог >0, единая перестановка слотов на запись (оказалась тождественной). DER здесь **относительный к CPU**, без эталонных speaker annotations.

| Backend | Совпадение активного набора за кадр с host CPU | Совпадение отдельных бинарных решений | Относительный DER | MAE логитов | RTF, только диаризация |
|---|---:|---:|---:|---:|---:|
| CPU host | 100% | 100% | 0 | 0 | 0,926 (только графы; другой хост) |
| GPU (LiteRT 2.2) | 100% | 100% | 0 | 0,0000164 | 0,246 |
| HTP (LiteRT 2.4.1) | 99,77% | 99,97% | 0,56% | 0,111 | 0,477 |

Отдельный синтетический smoke `HexagonSpikeTest`: валидные первые 13 строк нулевого input, CPU/HTP решения совпали 100%, max error логитов 0,177. Это тест фактического исполнения, не проверка качества на речи. Обе реальные диагностические проверки (GPU и HTP) завершились успешно; граф HTP не быстрее GPU. Для уверенного выпуска недостаточно одной записи, нужны реальные длинные диалоги, DER/overlap и термостабильность.

## Длительная нагрузка (5 минут)

Та же склейка из 75 файлов Golos, обрезанная до 300 с. `PipelineEnduranceBenchmark` — реальный CaptionPipeline, Compose UI, ASR GigaAM-v4, FULL, real-time подача PCM (микрофон не открыт). Два последовательных запуска на одном OnePlus; thermal status из PowerManager, ток из BatteryManager раз в 5 с. В обоих запусках путь `/sys/class/power_supply/battery/current_now` для adb shell вернул `Permission denied`. BatteryManager raw values ниже в заявленных API единицах (µA); их знак/масштаб на этой прошивке не проверен. Не считать измерением ватт, энергопотребления или подтверждением экономии батареи. Стартовые температуры отличались.

| Метрика | Обычный GPU APK | Экспериментальный HTP APK |
|---|---:|---:|
| Длительность поданной записи | 300 с | 300 с |
| Полный режим | 300 с | ~134 с (186 QNN шагов), затем LITE |
| RTF на 120-й секунде (оба ещё FULL) | 0,710 | 0,860 |
| Max cumulative RTF | 0,779 | 0,866 |
| Конечный суммарный RTF | 0,779 | 0,679 **смешанный FULL/LITE** |
| Конечный RTF ASR / Nemotron / CAM++ / VAD | 0,44 / 0,26 / 0,00 / 0,00 | 0,44 / 0,18 / 0,02 / 0,01 **смешанный** |
| Потерянные PCM блоки | 0 | 0 |
| Ошибок/переключений режима | 0 / нет | 1 / да (бюджет FULL) |
| Median raw BatteryManager, 15–120 с (22 пробы) | 487 | 232 |
| Battery temperature, 15–120 с | 31,6 → 32,6 °C | 34,6 → 34,6 °C |
| Thermal status max (весь запуск) | 0 | 0 |
| Peak PSS | 1641 MiB | 1897 MiB (включая JIT) |
| Instrumentation | PASS | FAIL (fallback FULL → LITE) |

Сравнение конечного RTF и тока за все 300 с некорректно: вторая половина HTP запуска уже не FULL. Порог штатного `FullRealtimeBudget` — 0,95 по трёхсекундным окнам; даже при среднем RTF <1 отдельное окно превышает бюджет. Следовательно требование «5 минут непрерывного FULL на HTP» **не выполнено**. Снижение raw current на сопоставимом отрезке — лишь сигнал для повторной контролируемой проверки, не вывод об энергоэффективности.

## Холодный запуск и размер

| Метрика | GPU | HTP |
|---|---:|---:|
| Компиляция encoder (30-с диагностический тест) | 2767 мс | 135230 мс |
| Загрузка всей диаризации | 2849 мс | 135421 мс |
| JIT encoder в endurance | — | 144666 мс |
| Полный startup pipeline в HTP endurance | — | 147444 мс |
| Debug APK (измеренные при тестах артефакты) | 771462301 B | 823789423 B |
| Дельта | — | +52327122 B, +49,90 MiB (+6,78%) |

В отдельном раннем smoke JIT encoder занял 88103 мс, первый HTP шаг — 300 мс. Кеш/JIT/AOT не оптимизировались. В экспериментальную сборку входят лицензии и notices оригинальных AAR — [third_party/hexagon](../third_party/hexagon/README.md); обычная сборка не включает QAIRT. Нужна отдельная юридическая проверка для публикации проприетарного runtime.

## Раунд 3 — AOT без JIT (только хост, телефона не было)

Граф B скомпилирован заранее (AOT) для SM8850/v81: LiteRT 2.4.1 `ai_edge_litert.aot` + Qualcomm compiler plugin и хостовый QAIRT SDK 2.52.0.261104 (именно эту версию закрепляет LiteRT 2.4.1). Экспериментальная сборка загружает готовый граф из несжатого asset через `Environment` только с dispatch-библиотекой. Каталога compiler plugin нет, поэтому JIT невозможен. Если граф не загрузился, используется GPU FP32. Из APK исключены compiler plugin, `libQnnHtpPrepare.so` (87 MiB) и DSP-библиотеки для всех архитектур, кроме v81.

| Вариант | Вход | AOT-артефакт | На HTP | Компиляция на хосте |
|---|---|---:|---|---:|
| **FP16** (в APK до раунда 4) | `nemotron3_diar_encoder_low_latency_fp16.tflite` | 218 462 176 B | весь граф, 1 `DISPATCH_OP` | 83 с |
| INT8 (PR #19) | `encoder_head.tflite` + `feature_stacker.tflite` | 111 980 016 + 578 928 B | 2 partition; `CONV_2D` upsampler остаётся на CPU | 30 с |
| A16W8 с калибровкой | FP16 → FP32 веса → `static_wi8_ai16`, 37 шагов calibration из conversation-4…7 | 127 883 408 B | весь граф, I/O int16 | 76–190 с |

Debug APK: обычный — 771 462 301 B (не изменился). Экспериментальный AOT — 961 026 164 B, то есть +189,6 MB: AOT-граф 218 MB лежит рядом с исходным FP16 для GPU fallback, а лишние QNN-библиотеки исключены. JIT-APK раунда 1 весил 823 789 423 B. FP16-артефакт детерминирован: SHA-256 `4cb88a8fc11e9e98c76c9ea3815043c645c6b2c5c7497f6ff226d148f97af541`, `scripts/hexagon-aot.sh` повторяет его побайтово. Context binary: QNN core API 2.41.0, backend 5.52.0, blob 4.0.6, dspArch 81. В APK runtime QAIRT 2.53.0. QNN проверяет совместимость binary при загрузке и не гарантирует её между версиями. Совместимость 2.52-blob с 2.53-runtime на телефоне ещё не проверена. Если не загрузится, будет GPU fallback и запись в logcat `NemotronBackend`. Тогда вместо `qnn-runtime:2.53.0` нужен runtime 2.52.

### Сверка на хосте (эмулятор HTP x86_64)

`qnn-net-run` с x86_64 `libQnnHtp.so` исполняет те же context binary, что пойдут на телефон. Скорость около 1 шага в минуту на 16 потоках, поэтому сверка open-loop. JVM-копия Android frontend/stream cache (`:eval:nemotronEval` из ветки `nemotron-int8`) прогнала 8 диалогов `eval-data/speaker` (275 шагов графа B) на host LiteRT CPU и сохранила входы каждого шага. Эти входы поданы в эмулятор. Сравнивались решения `logit > 0` во всех валидных строках шага (кеш + чанк) с CPU-логитами того же шага. Дрейф кеша в замкнутом цикле этим не учитывается. В раунде 1 на телефоне FP16 JIT в замкнутом цикле дал 99,77 %.

| Вариант на HTP (эмулятор) | Эталон CPU | Шаги / диалоги | Кадры | Совпадение активного набора | Бинарных решений | Отн. DER | MAE логитов |
|---|---|---:|---:|---:|---:|---:|---:|
| FP16 AOT | FP32 | 100 / 8 | 124 608 | **99,97 %** (99,95–99,99 % по диалогам) | 99,996 % | 0,039 % | 0,102 |
| INT8 AOT (+ `CONV_2D` на CPU) | INT8 | 50 / 8 | 62 592 | 99,78 % (99,44–99,99 %) | 99,97 % | 0,30 % | 0,153 |
| A16W8 AOT | FP32 | 50 / 8 | 62 592 | **60,28 %** (40–89 %; диалоги 0–3 — 57,5 %, 4–7 — 62,6 %) | 93,74 % | 57,1 % | 8,22 |

INT8: CPU-часть (`CONV_2D`) в эмуляции посчитана в FP32 с деквантованными весами. От XNNPACK-ядра она отличается не более чем на 0,4 %. Эталон INT8 здесь — INT8 на CPU. Сам INT8 на CPU в замкнутом цикле совпадает с FP32 на 99,10 % (PR #19). A16W8 сравнивается напрямую с FP32 CPU. CPU-интерпретатор LiteRT не исполняет этот int16-граф (abort), поэтому оценка A16W8 есть только через эмулятор. Calibration-диалоги 4–7 входят в выборку сверки, отдельно приведены 0–3. A16W8 в таком виде непригоден. Корреляция логитов 0,59, выход не обрезан (шкала int16 допускает ±43). Значит, точность теряется внутри графа. Наиболее вероятная причина — аддитивная маска −30000 в attention: в int16 шкала attention-score ≈ 0,92, и softmax теряет разрешение. Нужен смешанный рецепт: mask/softmax в FP16 или маска не через bias. Это отдельная работа.

### Телефон: FP16 AOT на OnePlus 15 (2026-12-10)

`hexagon-device.sh`, 300 с Golos, FULL, GigaAM-v4. 2.52-blob загрузился в runtime 2.53 из APK.

| | GPU | HTP FP16 AOT |
|---|---:|---:|
| Загрузка encoder | 3790 мс | **1223 мс** (JIT был 135 с) |
| RTF диаризации (диагностика) | 0,263 | 0,467 |
| RTF pipeline: конечный / max | 0,621 / 0,621 | 0,712 / 0,876 |
| FULL 300 с | да | нет, LITE примерно через 2,5 мин |
| `engineErrors` | 0 | 1 |

Ток не измерен: телефон заряжался по USB (`chargingPlug=2`). Единственная «ошибка движка» — не исключение инференса. Это сообщение `onError` из `CaptionPipeline` (переход FULL → LITE по `FullRealtimeBudget`: «Телефон не успевает за „Все собеседники“»). Benchmark считает любой `onError` ошибкой. Исключение HTP перевело бы pipeline в TEXT_ONLY, а не в LITE. По `stageRtf` (CAM++ 0,05) после перехода работал LITE. Теперь benchmark пишет тексты в `engineErrorMessages`, а `hexagon-device.sh` выводит их в summary, добавляет теги `Pipeline.*` в logcat и отмечает зарядку.

## Раунд 4 — смешанная точность (только хост)

Шаг FP16 на HTP медленнее GPU. В A16W8 точность падала, гипотеза — аддитивная маска −30000 и softmax в int16. Поэтому квантуем только матричные операции (99 % из 125,5 GFLOP шага: FC 106, BATCH_MATMUL 18,6, CONV 1,0). Mask add, softmax, нормализация (ABS/REDUCE_MAX/DIV/RSQRT), GELU, RoPE и residual остаются float, на HTP это FP16. Сверка по-прежнему FP32 CPU (тот же dump, 16 шагов: по 2 на каждый из 8 диалогов). Калибровка — conversation-0/2/4/6, каждый 4-й шаг (38 шагов). Значит, 1/3/5/7 — hold-out.

| Вариант (AOT, эмулятор HTP) | Активный набор: все / calib / hold-out | Мин. по диалогу | MAE логитов | AOT-артефакт | Q/DQ в графе |
|---|---:|---:|---:|---:|---:|
| FP16 | 99,97 % / 99,94 % / 100 % (8 шагов) | — | 0,10 | 218 462 176 B | — |
| A16W8 весь граф (раунд 3) | 60,28 % | 40 % | 8,22 | 127 883 408 B | I/O int16 |
| v2: FC+CONV A16W8, BMM FP16 | 99,66 % (12 шагов, диалоги 0–1) | — | 0,55 | 126 674 880 B | — |
| v1: FC+BMM+CONV A16W8 | 99,77 % / 99,72 % / 99,83 % (22 шага: 99,77 %) | 99,30 % | 0,56 | 126 855 104 B | 251 / 251 |
| **v5: FC W8A8, BMM+CONV A16W8** (в APK) | **99,77 % / 99,76 % / 99,78 %** | 99,47 % | 0,67 | **122 398 656 B** | 251 / 251 |

Справочно: только FC W8A8 на CPU LiteRT, остальное FP32 — 99,75 %. Ещё перевести RESHAPE/TRANSPOSE/GELU в int16 нельзя: Q/DQ растёт до 350/350, поэтому вариант отброшен без эмуляции. Гипотеза подтверждена: если mask add и softmax остаются FP16, совпадение растёт с 60 % до 99,8 %. Вход и выход v5 — float32, тензоры те же, что у FP16. Kotlin менять не нужно. Debug APK `-PhexagonSpike=true` — 869 419 327 B вместо 961 026 436 B.

**Скорость на хосте не измерить.** `qnn-net-run --profiling_level detailed` в x86-эмуляторе даёт cycles по операциям, но это время эмуляции. Для FP16 в нём доминирует Softmax (45 %), Mul/Add — 27 %, FC — 9 %. Для v1 GELU (float в обоих графах) вырос примерно в 30 раз, Q/DQ — 40 %. Цифры зависят от нагрузки хоста и не отражают HMX/HVX. Оценка по устройству: FP16 даёт около 336 мс на 125,5 GFLOP, то есть ~0,37 TFLOPS, далеко от пика HMX. 99 % FLOP теперь int8×int8 (FC) и int16×int8 (BMM). Ожидание: если FP16-шаг ограничен матмулами, RTF диаризации снизится с 0,467 до уровня GPU (≈0,25) или ниже. Если ограничен softmax/elementwise или 251 парой Q/DQ, выигрыш небольшой. Нужен замер на телефоне. Полезно также QNN profiling на устройстве (`HexagonSpikeTest`, step ms).

## Повтор эксперимента

```bash
export QAIRT_SDK_ROOT=~/qairt/qairt/2.52.0.261104
export LIBCXX_DIR=~/.cache/hexagon-parity/work/libcxx
scripts/build-apks.sh                          # Docker: восстановление графов, проверка SHA, пять APK в artifacts/apks/
scripts/ci.sh                                  # без SDK Qualcomm и без AOT: unit tests, lint, universal и androidTest
scripts/hexagon-aot.sh fp16 SM8650             # отдельно пересобрать один граф (по умолчанию — все четыре)
scripts/docker-gradle.sh -Psoc=sm8650 :app:assembleDebug
scripts/hexagon-device.sh <serial> <public.wav> 120  # GPU против HTP на SM8850
```

`HexagonSpikeTest` (`-e hexagonSpike true`) сравнивает GPU FP32 и AOT HTP на синтетическом входе. `DiarizationDiagnosticTest` и `PipelineEnduranceBenchmark` запускаются из `hexagon-device.sh`. Не хранить в Git аудио, сырые логиты, device logs или benchmark JSON. Сравнивать только одинаковые непрерывные интервалы FULL.

**План на момент раунда 4:** GPU остаётся по умолчанию. На OnePlus 15 (не на зарядке, если нужен ток) повторить `hexagon-device.sh` с v5. HTP имеет смысл, если RTF диаризации не хуже GPU (0,263) и FULL держится 300 с; затем замкнутая сверка на телефоне (`DiarizationDiagnosticTest`). Если v5 не быстрее FP16 — узкое место не матмулы, нужен device-профиль QNN.

## Round 4 on device: v5 mixed precision is slower than FP16 (2026-12-12)

`scripts/hexagon-device.sh`, OnePlus 15, same 300 s Golos WAV, phone on AC charger (current not comparable).

| backend | load, ms | diarization RTF | fell back to LITE | pipeline RTF final / max | APK |
|---|---:|---:|---|---:|---:|
| GPU FP32 | 3151 | 0,288 | no | 0,562 / 0,681 | 771 MB |
| HTP FP16 (round 3) | 1223 | 0,467 | yes | 0,712 / 0,876 | 961 MB |
| HTP v5 (FC W8A8, BMM+Conv A16W8) | 701 | **0,728** | yes, after 6 s | 0,449 / 1,037 | 865 MB |

v5 keeps 99,77 % frame agreement on the host emulator but runs ~1,6× slower than FP16 on the phone, so the step is not bound by the matrix ops; the 251 quantize/dequantize pairs around FP16 mask/softmax/GELU likely dominate. After the fallback the pipeline also dropped audio once (+59 s). GPU stays the FULL backend; the NPU only wins on load time.

## On battery, no fallback: HTP FP16 vs GPU (2026-12-12)

OnePlus 15 unplugged, 120 s of the same WAV per backend, FULL→LITE budget disabled locally for the measurement only (not committed), HTP = FP16 AOT graph (`scripts/hexagon-aot.sh fp16`). One short run each, HTP second; treat as indicative.

| backend | load, ms | diarization RTF | pipeline RTF final | dropped audio blocks | median battery current (BatteryManager raw) | PSS after warm-up | temp °C |
|---|---:|---:|---:|---:|---:|---:|---|
| GPU FP32 | 3901 | 0,253 | 0,708 | **178** | 397 | 1,22 GB | 33,6→35,1 |
| HTP FP16 | 659 | 0,444 | 0,802 | 4 | **226** (−43 %) | 0,61 GB | 35,1→35,1 |

On battery the NPU draws about 43 % less current, uses half the memory and loses fewer audio blocks than the GPU, even though its own step is slower. The GPU run kept FULL only because the budget was off and dropped audio repeatedly, which points at the budget check (it sums ASR CPU time and diarization accelerator time although they run in parallel) and at GPU/UI contention.

## Проверка FP16 с бюджетом по отставанию (2026-12-14)

**OnePlus 15, SM8850.** Один WAV, GigaAM-v4, 180 с на каждый backend, COOL_C=60. Штатный бюджет из #30, без локальных отключений. Телефон был подключён к AC в обоих тестах: эти данные не измеряют экономию батареи.

| Backend | Загрузка диаризации, мс | RTF диаризации (диагностика) | RTF ASR / Nemotron (pipeline) | FULL | Потеряно блоков / ошибок движков | PSS после прогрева | Температура, °C |
|---|---:|---:|---:|---:|---:|---:|---|
| GPU FP32 | 4886 | 0,340 | 0,42 / 0,36 | 180/180 с | 0 / 0 | 1199 МиБ | 40,0 → 40,7 |
| HTP FP16 | 834 | 0,511 | 0,40 / 0,41 | 180/180 с | 0 / 0 | 607 МиБ | 40,3 → 39,6 |

Повтор на финальном универсальном APK, 180 с от сети: непрерывная запись `NemotronBackend` подтвердила загрузку NPU (557 мс), без отката HTP → GPU. FULL 180/180 с, 0 потерянных блоков, 0 ошибок, конечный RTF 0,719, PSS после прогрева 673 МиБ. Instrumentation PASS. После замеров `stay_on_while_plugged_in` возвращён в 0.

**Galaxy S24 Ultra, SM8650/v75:** телефона для проверки нет. QAIRT 2.52.0.261104 в Docker скомпилировал FP16 в один `DISPATCH_OP`. На x86 HTP-эмуляторе сравнили четвёртый и предпоследний шаг каждого из восьми диалогов с сохранёнными FP32 CPU логитами: 16 шагов, 22 040 валидных кадров; совпали 99,9773 % активных наборов и 99,9972 % бинарных решений, относительный DER 0,031 %, MAE 0,1043. Это open-loop паритет, не замер RTF или поведения прошивки Samsung.

**Размер debug APK.** GPU-only: 771 495 069 Б; универсальный финальный: 1 195 412 106 Б (**+423 917 037 Б / +404,28 МиБ**). В сравнении на телефоне универсальный APK был на 1344 Б больше: после него из зависимостей убрана необязательная Play AI Delivery. Графы SM8650 / SM8850 занимают 228 739 040 / 218 462 176 Б. Для уменьшения размера можно выпускать три офлайн-APK: S24 Ultra (v75), OnePlus (v81) и GPU-only. Каждый NPU-вариант содержит только свой граф и DSP-библиотеки, но сохраняет GPU-граф для отката. Split только по ABI не различает эти телефоны: оба arm64-v8a. Скачивание графов при запуске не требуется и не предлагается. Next: a longer unplugged run and a budget based on queue backlog instead of summed compute.
