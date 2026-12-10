# Экспериментальный комплект Hexagon HTP

В обычной сборке этот комплект отсутствует. `-PhexagonSpike=true` добавляет Android AAR ниже; бинарные AAR не хранятся в Git и не распространяются отдельно от приложения. Лицензии и неизменённые уведомления из AAR включаются также в assets экспериментального APK.

| Maven | SHA-256 AAR | Лицензия / уведомления |
|---|---|---|
| `com.google.ai.edge.litert:litert:2.4.1` | `0d49ab9546289cba4fd3124fcb4fdec000b782735e666bed4941968e26e73373` | `litert-common/` |
| `com.google.ai.edge.litert:litert-api:2.4.1` | `7579c5566f227643990d7d49e9316ab4a9e2732e36842e76d51e7eb32d1eeeaa` | `litert-common/` |
| `com.google.ai.edge.litert:litert-gpu:2.4.1` | `6364a5376c5e5634730dd3b937fc15826e3942ef5ceb7587be2a8b4b06fe6481` | `litert-common/` |
| `com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.4.1` | `bcdb085afef54baea3624fa6effc98c0535a06aad97e969f7e87b25303e8599d` | `litert-qualcomm/` |
| `com.qualcomm.qti:qnn-runtime:2.53.0` | `19145be81c2a0d9d067a8b9570dbda29686946757f482337cff25fd8126bccb7` | `qairt/LICENSE.pdf`, `qairt/NOTICE.txt` |

Три первых AAR содержат побайтово одинаковые LICENSE и THIRD_PARTY_NOTICE, поэтому сохранена одна копия. LiteRT — Apache-2.0; лицензию LiteRT нельзя переносить на QAIRT. В QAIRT AAR находится Qualcomm AI Stack License: §1 разрешает распространение объектного кода только как составной части приложения, §2(b) требует сохранить уведомления, §2(c) — соблюдать сторонние лицензии. В опубликованном POM (`qairt/qnn-runtime-2.53.0.pom`) указана другая лицензия ([AI Model Hub License](https://softwarecenter.qualcomm.com/api/download/software/licenses/ai_model_hub/v1/LICENSE.pdf)); это расхождение не устранено. В эксперименте сохранены именно документы из AAR. Перед публичным распространением подтвердить у Qualcomm применимые условия сублицензии, экспорт и расхождение документов. QAIRT проприетарен; FLOSS/F-Droid-вариант должен оставаться без него.

AOT-граф `models/nemotron-htp/nemotron3_diar_encoder_htp_sm8850.tflite` (смешанная точность, docs/hexagon-spike.md) в assets экспериментального APK создаёт `scripts/hexagon-aot.sh`. Это веса Nemotron (OpenMDW-1.1, `models/licenses/NEMOTRON-*`), частично квантованные (ai-edge-quantizer, int8) и скомпилированные хостовым QAIRT SDK 2.52.0.261104 по той же Qualcomm AI Stack License. Сам SDK не распространяется и в APK не входит. Из AAR в APK попадают только `libLiteRtDispatch_Qualcomm.so`, `libQnnHtp.so`, `libQnnSystem.so` и `libQnnHtpV81{Stub,Skel}.so`.
