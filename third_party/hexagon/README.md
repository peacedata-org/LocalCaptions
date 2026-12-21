# Комплект Hexagon HTP

Универсальная сборка и сборки для конкретных SoC включают QAIRT; бинарные AAR не хранятся в Git и не распространяются отдельно от приложения. Лицензии и неизменённые уведомления из AAR включаются также в assets соответствующего APK.

| Maven | SHA-256 AAR | Лицензия / уведомления |
|---|---|---|
| `com.google.ai.edge.litert:litert:2.4.1` | `0d49ab9546289cba4fd3124fcb4fdec000b782735e666bed4941968e26e73373` | `litert-common/` |
| `com.google.ai.edge.litert:litert-api:2.4.1` | `7579c5566f227643990d7d49e9316ab4a9e2732e36842e76d51e7eb32d1eeeaa` | `litert-common/` |
| `com.google.ai.edge.litert:litert-gpu:2.4.1` | `6364a5376c5e5634730dd3b937fc15826e3942ef5ceb7587be2a8b4b06fe6481` | `litert-common/` |
| `com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.4.1` | `bcdb085afef54baea3624fa6effc98c0535a06aad97e969f7e87b25303e8599d` | `litert-qualcomm/` |
| `com.qualcomm.qti:qnn-runtime:2.53.0` | `19145be81c2a0d9d067a8b9570dbda29686946757f482337cff25fd8126bccb7` | `qairt/LICENSE.pdf`, `qairt/NOTICE.txt` |

**Включаем QAIRT в APK «Пары слов».** §1 Qualcomm AI Stack License из AAR разрешает распространять объектный код в составе приложения. Не публикуем библиотеки отдельно. Сохраняем лицензии и уведомления из AAR в `assets/` (§2(b)) и соблюдаем лицензии сторонних компонентов (§2(c)). Для трёх первых AAR достаточно одной копии: их LICENSE и THIRD_PARTY_NOTICE побайтово совпадают. Лицензия Apache-2.0 для LiteRT не распространяется на QAIRT.

FP16 AOT-графы для SM8550/SM8650/SM8750/SM8850 создаёт `scripts/hexagon-aot.sh`. Это веса Nemotron (OpenMDW-1.1, `models/licenses/NEMOTRON-*`), скомпилированные хостовым QAIRT SDK 2.52.0.261104 по той же Qualcomm AI Stack License. Сам SDK не распространяется и в APK не входит. Из AAR в APK попадают только `libLiteRtDispatch_Qualcomm.so`, `libQnnHtp.so`, `libQnnSystem.so` и одна пара `libQnnHtpV<N>{Stub,Skel}.so` (N = 73, 75, 79 или 81).
