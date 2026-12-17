# FLEURS Russian development split

Alexis Conneau, Min Ma, Simran Khanuja, Yu Zhang, Vera Axelrod, Siddharth Dalmia, Jason Riesa, Clara Rivera and Ankur Bapna. *FLEURS: Few-shot Learning Evaluation of Universal Representations of Speech* (2022). [Google FLEURS](https://huggingface.co/datasets/google/fleurs/tree/70bb2e84b976b7e960aa89f1c648e09c59f894dd/data/ru_ru), [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/); license text alongside this notice. No endorsement implied.

`tools/voice_corpus.py` verifies `audio/dev.tar.gz` (SHA-256 `4dc533cd0f312f749bd6d0fe968f3183288d938e07ed97dc141d9f10570457f9`), takes the middle four seconds of the first 288 recordings at least four seconds long, and converts IEEE float audio to signed PCM16. The host evaluator maps those clips to unit-length 192-dimensional CAM++ vectors. These are recordings, not 288 asserted distinct speaker identities. No audio or transcripts are shipped.
