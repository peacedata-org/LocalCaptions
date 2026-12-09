# Оценка качества распознавания

Цель — измерять каждое изменение ASR (модель, квантование, нарезка, потоковое состояние) на одном и том же наборе и на реальном телефоне, а не по чужим бенчмаркам.

## Набор данных: Golos (SberDevices)

Используется тестовая часть корпуса **Golos** — <https://github.com/salute-developers/golos>.

> Golos dataset © SberDevices (ПАО Сбербанк). Распространяется по «Публичной лицензии с указанием авторства и сохранением условий» (переработка CC BY-SA 4.0): [ru](https://github.com/salute-developers/golos/blob/master/license/ru.pdf), [en](https://github.com/salute-developers/golos/blob/master/license/en_us.pdf).
> Karpov N., Denisenko A., Minkin F. *Golos: Russian Dataset for Speech Research.* Interspeech 2021. [arXiv:2106.10161](https://arxiv.org/abs/2106.10161)

Спасибо команде SberDevices за открытый корпус.

| Домен | Тест, клипов | Часов | Что это |
|---|---|---|---|
| crowd | 9 994 | 11,2 | краудсорсинг, телефон у рта |
| farfield | 1 916 | 1,4 | запись умной колонкой на расстоянии — ближе всего к телефону на столе |

Ограничение: это короткие (3–5 с) реплики одного человека, обращённые к ассистенту. Набор хорош для сравнения моделей и регрессий, но не заменяет записи настоящих разговоров (перебивания, несколько собеседников, длинные сессии).

Аудио в Git не хранится: `eval-data/` в `.gitignore`.

## Как запустить

```bash
# 1. Скачать тестовую часть (WAV 16 кГц mono, 1,3 ГБ) в eval-data/golos/
curl -L -o eval-data/golos/test.tar https://cdn.chatwm.opensmodel.sberdevices.ru/golos/test.tar

# 2. Детерминированная выборка: 300 crowd + 300 farfield (≈0,6 ч)
python3 tools/asr_eval.py prep --set golos-quick
#    Полный тест: --set golos-full --crowd -1 --farfield -1

# 3. Всё сразу: scripts/ci.sh eval <ip:port>. Или вручную: собрать и установить app + androidTest, один раз открыть приложение,
#    чтобы модели установились. Затем прогон на телефоне и подсчёт:
python3 tools/asr_eval.py run --set golos-quick --engine tone gigaam-v4 --serial <ip:port> --label "что изменили"

# Пересчитать без телефона:
python3 tools/asr_eval.py score --set golos-quick --engine gigaam-v4
```

`AsrEvalBenchmark` (androidTest) подаёт каждый клип настоящему движку пакетами по 100 мс, как живые субтитры, затем `flush()` и `reset()`. Включается только аргументом `asrEvalEngine`; обычный прогон device-tests его пропускает.

## Метрики

- **WER / CER** после нормализации: нижний регистр, `ё→е`, пунктуация удаляется. Эталон Golos записан словами без пунктуации, поэтому столбец `digits` показывает, сколько гипотез содержат цифры — это ошибки формата, а не обязательно распознавания.
- **RTF** — время вычислений / длительность аудио на телефоне.
- Результаты: `eval-data/results/<set>--<engine>--<время>.json` с ревизией Git и меткой; `score` печатает Δ относительно предыдущего прогона. Худшие клипы — `eval-data/<set>/worst-<engine>.txt`.
