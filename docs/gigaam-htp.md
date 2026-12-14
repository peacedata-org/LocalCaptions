# GigaAM-v4 на Hexagon: результат проверки

**Оставляем ASR на ORT CPU int8.** Получили статический LiteRT-энкодер, но не полный потоковый граф, который одновременно даёт корректные выходы и исполняется на HTP. Ни наличие `.tflite`, ни успешное создание QNN context binary этого не доказывают. Онбординг, каталог моделей, APK и настройки NPU не менялись. Подготовка Nemotron остаётся отдельной от ASR.

## Что переносили

`GigaAmEngine` принимает PCM; log-mel, ONNX frontend (subsampling ×4), RNNT prediction/joint и публикация текста остаются прежними. Нормальный шаг — 16 mel-кадров → `features[1,4,768]` → `encoded[1,768,4]`. У последнего шага физический размер тот же, **валидная** длина может быть меньше. В исходном step 59 входов и 58 выходов: кроме признаков и счётчиков, 54 тензора истории. На reset обнуляются история, `position` и `cache_valid`. Один только reshape входа не убирает динамическую маску внимания.

Проверяли от `ef7f46f`, FP32 ONNX — 948 135 266 Б, SHA-256 `4667a003930a4efa640a510b418e21c0c6897b2987bbb656693c12fc21231980`; штатный int8 step — 240 140 760 Б, `edbf6dea84cdf5fc769026db8ea2ed9cdb095c30b06d9543576d8e7b28596d30`. Развернули ровно 4 кадра и фиксированный `context_frames=4`; `feature_lengths`, позицию и кеш в полном графе не замораживали.

| Путь | Результат |
|---|---|
| ORT QNN EP | Наименьшее изменение *при условии*, что QNN примет текущий граф. На x86 с ORT 1.32.0, EP 2.8.0 и QAIRT 2.52 проверили SM8650 (`soc_model=57`, `htp_arch=75`). Статический штатный int8: EP отклонил `DynamicQuantizeLinear` и `MatMulInteger`. Полный статический FP32 с `enable_htp_fp16_precision=1`: финализация QNN завершилась кодом 1002, и при запрете CPU fallback, и при разрешённых разделах CPU. Регистрация EP сама по себе не ускоряет ASR. |
| ONNX → LiteRT → тот же Qualcomm plugin, что у Nemotron | `onnx2tf` 2.6.9, direct FlatBuffer. FP32 CPU на десяти детерминированных шагах совпал с ORT (косинус ≈1). Обычный FP16-файл (474 411 912 Б): **ни одного конечного значения из 3072** в `encoded` на каждом из десяти шагов CPU; FP32 на тех же входах конечен. AOT LiteRT 2.4.1 разбил 3655 операций на 42 HTP-раздела (3611 выбранных); и v75, и v81 завершились `bad fa_persistent_id_t` при подготовке. |
| LiteRT, смешанная точность | Перевели только большие FP32-константы (≥64 КиБ, 135 тензоров) в FP16 + `DEQUANTIZE`. Активации, маска, нормализация и кеш на CPU остаются FP32. Файл 474 993 732 Б, `f97bb2f773c41d3f0eb40c941297dcd7d2505f5ac43e253a9b5ed3d166b37bdd`. CPU smoke конечен, в том числе при `valid=3`. На обоих целевых SoC AOT выбрал 3746/3790 операций, 43 раздела, но QNN отклонил `Cast_1264` (3110). Это рабочий контроль качества, **не** backend для телефона. |
| ONNX → QAIRT напрямую | `qairt-converter --float_bitwidth 16` создал DLC 475 310 712 Б. С полным контрактом v75 отказал при финализации `/Or` (`q::LogicalCompare`, 1002). Частичный случай ниже компилируется. Новый JNI-движок ради этого не добавляли. |

**Отдельная проверка прогретого шага.** При `valid=4`, `cache_valid=32` и выровненной позиции специализированный граф принимает только признаки и 54 кеша. На шагах 8–11 синтетического потока его FP32 выход и все следующие кеши совпали с общим ORT-графом (max abs = 0). Такой граф **нельзя** вызывать при старте, коротком хвосте или reset. Прямой QAIRT собрал context 479 928 320 Б (v75) и 480 202 752 Б (v81). На одном и том же шаге публичной речи (Golos, позиция 40, кеш 32), с нативными FP16 входами/выходами, `qnn-net-run` вернул в `encoded` только 2680/3072 конечных значений на эмуляторе v75 и 2592/3072 на v81; эталон FP32 — 3072/3072. Эти открытые шаги не являются замером WER. Нет основания выдавать эмуляторные миллисекунды за задержку телефона.

## Качество на Golos

Один `golos-quick`, 600 клипов, 300 crowd + 300 farfield, 2812 слов; SHA-256 `list.txt` — `f300104ed3d3c39d0b22e75f41b53e737e46cf389800800fc9edef8d6119b9eb`. Host eval подаёт блоки по 100 мс и дополняет запись двумя секундами тишины для endpointing. Задержка первого слова — по аудиочасам от начала речи, не до пикселя на дисплее. Все три прогона завершены, не ограничены одинаковым коротким префиксом.

| Энкодер, host CPU | WER / CER, % | WER farfield, % | Первое слово p50 / p90, мс | Финал после конца речи p50, мс | Переписано слов / незавершённых клипов | RTF |
|---|---:|---:|---:|---:|---:|---:|
| Штатный ORT int8 | 11,52 / 7,37 | 7,44 | 700 / 1680 | 1262 | 0 / 1 | 0,159 |
| ORT статический FP32 | 10,88 / 7,10 | 6,70 | 700 / 1660 | 1260 | 0 / 0 | 0,344 |
| LiteRT W16/F32, XNNPACK | 10,88 / 7,10 | 6,70 | 700 / 1660 | 1260 | 0 / 0 | 0,286 |

У LiteRT W16/F32 и FP32-контроля **600/600 финальных строк идентичны**, включая регистр, числа и пунктуацию. Против текущего int8 отличаются 85 строк; в 40 меняется последовательность знаков пунктуации, в 4 — записанных цифрами чисел. Доля финалов с конечным знаком 90,71 → 91,97 %. ΔWER −0,64 п.п., ΔCER −0,27 п.п. Это сравнение *на CPU*: порог +0,3 п.п. выполнен для FlatBuffer, но не подтверждён для HTP. RTF — один прогон на общей рабочей станции; запускали и другие задачи. Не трактовать разницу как изолированный бенчмарк.

## Размер и лицензии

Универсальный debug APK по `scripts/ci.sh` — **798 197 041 Б**. Размер до/после один: эксперимент не добавляет файлов в APK. Для смешанного кандидата понадобилось бы хранить ещё 474 993 732 Б *до упаковки* при сохранении CPU fallback, плюс отдельный JIT-кеш; это не измеренный размер нового APK. Подготовка ASR в онбординге/Настройках не запускалась — времени JIT двух моделей нет.

[Отдельный плагин Qualcomm](https://github.com/onnxruntime/onnxruntime-qnn/releases) не требует подменять основной ORT на старый Microsoft AAR: `com.qualcomm.qti:onnxruntime-android-qnn:2.9.0` для QAIRT 2.53 — **1 856 669 Б** в Maven, `libonnxruntime_providers_qnn.so` arm64 — **4 918 248 Б** до упаковки. Вариант 2.8.0 для доступного SDK 2.52 — 1 758 985 Б в Maven. Это не включает QAIRT; он уже нужен Nemotron. MIT распространяется на плагин, не на DSP-библиотеки. См. [third_party](../third_party/README.md).

## Воспроизведение

Весов, WAV, гипотез, дампов и данных телефона в Git нет. Скрипты в `experiments/gigaam-htp/` — только для проверки. Запускать Python-инструменты внутри Docker; ниже `/w` — worktree, `/q` — QAIRT SDK. Использовали `localcaptions-aot-fp16` (`docker/hexagon.Dockerfile`, Python 3.12), отдельные venv для ORT/ONNX и `onnx2tf` с его собственными зависимостями. Библиотеки хоста: `QAIRT_LIB_PATH=/q/lib/x86_64-linux-clang`, `LD_LIBRARY_PATH=$LIBCXX_DIR:$QAIRT_LIB_PATH`. `python -I` для Python из образа с LiteRT 2.4.1, не интерпретатора из venv конвертера.

```bash
# В контейнере, ORT 1.32.0 / ONNX 1.23.2. D — каталог для результатов, FP32 — исходный step.
E=experiments/gigaam-htp
python "$E/fix_step.py" "$FP32" "$D/step.onnx"
python "$E/fix_step.py" "$D/step.onnx" "$D/steady.onnx" --steady
# В venv onnx2tf==2.6.9. Не переставлять оси признаков или кешей.
onnx2tf -i "$D/step.onnx" -o "$D/tfl" -tb flatbuffer_direct -nuo \
  -kat features $(printf 'cache_%s ' {0..53})
/usr/local/bin/python -I "$E/weight_fp16.py" "$D/tfl/step_float32.tflite" "$D/w16.tflite"
# LiteRT AOT: тот же aot_compile.aot_compile(..., target=target.Target(target.SocModel[soc]),
# keep_going=False), что в scripts/hexagon-aot.sh, но вход — GigaAM.
qairt-converter -i "$D/step.onnx" -o "$D/step.dlc" --float_bitwidth 16
qnn-context-binary-generator --model libQnnModelDlc.so --backend libQnnHtp.so \
  --dlc_path "$D/step.dlc" --binary_file step75 --output_dir "$D" --config_file "$D/ctx.json"
```

`ctx.json`: `{"backend_extensions":{"shared_library_path":"libQnnHtpNetRunExtensions.so","config_file_path":"/w/artifacts/htp.json"}}`; содержимое `htp.json`: `{"devices":[{"device_id":0,"dsp_arch":"v75"}]}`. Для v81 заменить ревизию. Для проверки прогретого графа подставить `steady.onnx`, **не** использовать его как полный энкодер.

Для сверки собранного `steady` context — в модельном каталоге `STATIC` заменить только step полным статическим FP32 ONNX, затем выполнить:

```bash
python "$E/dump_steady_step.py" "$STATIC" eval-data/golos-quick "$D/fixture"
qnn-net-run --backend libQnnHtp.so --retrieve_context "$D/steady75.bin" \
  --input_list "$D/fixture/list" --output_dir "$D/em75" --use_native_input_files --use_native_output_files
```

Сравнить `$D/em75/Result_0/encoded_native.raw` (little-endian FP16, 3072 значения) с `$D/fixture/expected.npy` из полного ORT-графа. Проверить `isfinite` **до** вычисления метрики близости. Для телефона скопировать те же сырые входы, в `list` заменить пути, передать контекст его ревизии, а не контекст v75.

Для WER штатного int8 — `python3 tools/asr_eval.py run --host --set golos-quick --tag htp-before`. Для контроля ORT скопировать каталог модели, заменить только `rnnt_dynamic_stream_step.onnx` статическим FP32 и передать `--model-dir` и другой `--tag`. Для прогона *самого FlatBuffer*, а не экспортированного ONNX, использовали одноразовую копию checkout; `host-only.patch` заменяет только вызов step локальным Unix-сокетом. В отдельном Docker с LiteRT запустить `python -I experiments/gigaam-htp/eval_encoder.py <w16.tflite> <путь-к-копии>/asr.sock`; в копии применить `git apply <путь-к-host-only.patch>` и запустить ту же команду `run --host` с исходным CPU `--model-dir` и `--tag htp-w16`. Копия должна видеть подготовленный `eval-data/golos-quick`. Патч не применяется к коду приложения. Сокет передаёт один шаг за запрос; кеш замкнут на выход предыдущего шага кандидата, кроме reset. Этот RTF включает IPC и не предсказывает RTF NPU.
