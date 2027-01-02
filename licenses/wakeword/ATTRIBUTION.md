# Hey Muse — Japanese and English

The bilingual model uses synthesized speech, with changes to timing, pitch, level, background noise and room acoustics. Training and evaluation use separate speakers or recordings. Original recordings and synthesis tools are not bundled.

## Speech and audio credits

- [hexgrad, Kokoro v1.0 (includes Koniwa tnc https://github.com/koniwa/koniwa CC BY 3.0 and SIWIS https://datashare.ed.ac.uk/handle/10283/2353 CC BY 4.0)](https://huggingface.co/hexgrad/Kokoro-82M/tree/f3ff3571791e39611d31c381e3a41a3af07b4987/) — [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0), training, calibration, evaluation
- [Rhasspy Piper, en_US-libritts-high. LibriTTS, Zen et al. https://openslr.org/60/ (CC BY 4.0)](https://huggingface.co/rhasspy/piper-voices/tree/b35e8d70c72a6e090b48d2886a80bce91d8a9593/) — [MIT](https://opensource.org/license/mit), training, calibration, evaluation
  - [en_GB-alba-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_GB/alba/medium/MODEL_CARD) — https://creativecommons.org/licenses/by/4.0/
  - [en_GB-cori-high](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_GB/cori/high/MODEL_CARD) — public domain
  - [en_GB-cori-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_GB/cori/medium/MODEL_CARD) — CC BY 4.0 (Hi-Fi Multi-Speaker English TTS Dataset, NVIDIA Corporation)
  - [en_US-hifi_tts_92-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/hifi_tts_92/medium/MODEL_CARD) — CC BY 4.0 (Hi-Fi Multi-Speaker English TTS Dataset, NVIDIA Corporation)
  - [en_US-joe-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/joe/medium/MODEL_CARD) — CC0
  - [en_US-john-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/john/medium/MODEL_CARD) — public domain
  - [en_US-kathleen-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/kathleen/medium/MODEL_CARD) — CC0
  - [en_US-kristin-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/kristin/medium/MODEL_CARD) — public domain
  - [en_US-libritts-high](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/libritts/high/MODEL_CARD) — CC BY 4.0
  - [en_US-ljspeech-high](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/ljspeech/high/MODEL_CARD) — public domain
  - [en_US-ljspeech-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/ljspeech/medium/MODEL_CARD) — public domain
  - [en_US-mike-medium](https://huggingface.co/rhasspy/piper-voices/blob/b35e8d70c72a6e090b48d2886a80bce91d8a9593/en/en_US/mike/medium/MODEL_CARD) — CC0
  - Hi-Fi Multi-Speaker English TTS, Bakhturina et al., NVIDIA, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), https://openslr.org/109/
  - CSTR Alba, University of Edinburgh, [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/), https://datashare.ed.ac.uk/handle/10283/3270
  - LibriVox and LJ Speech (public domain), OHF-Voice datasets (CC0).
- [FLEURS, Conneau et al. (2022), Google, Japanese and US English](https://huggingface.co/datasets/google/fleurs/tree/70bb2e84b976b7e960aa89f1c648e09c59f894dd/) — [CC-BY-4.0](https://creativecommons.org/licenses/by/4.0/), training, calibration, evaluation
- [LibriSpeech, Panayotov et al. (2015), OpenSLR 12, train-clean-100, development and test sets](https://huggingface.co/datasets/openslr/librispeech_asr/tree/71cacbfb7e2354c4226d01e70d77d5fca3d04ba1/) — [CC-BY-4.0](https://creativecommons.org/licenses/by/4.0/), training, calibration, evaluation
- [HTS Voice Mei, MMDAgent Project Team, © 2009–2013 Nagoya Institute of Technology, Department of Computer Science](https://pypi.org/project/pyopenjtalk-plus/0.4.1.post11/) — [CC-BY-3.0](https://creativecommons.org/licenses/by/3.0/), evaluation
- [AMI Meeting Corpus, AMI Consortium, single distant microphone (training and test sets)](https://huggingface.co/datasets/edinburghcstr/ami/tree/46f28f2503e2ec48f8867a84eef356c70476beab/) — [CC-BY-4.0](https://creativecommons.org/licenses/by/4.0/), training, calibration, evaluation
- [MUSAN (Snyder, Chen & Povey, 2015), Free Sound background noise recordings](https://huggingface.co/datasets/FluidInference/musan/tree/3edcfdf89b56dbe6a395ff29f9c29489e03d1321/noise/free-sound/) — [Public-Domain](https://creativecommons.org/publicdomain/mark/1.0/), training, evaluation
- [J. S. Bach, Prelude in C major BWV 846, performed by Kimiko Ishizaka, Open Well-Tempered Clavier (2015)](https://commons.wikimedia.org/w/index.php?title=File:Kimiko_Ishizaka_-_Bach_-_Well-Tempered_Clavier,_Book_1_-_01_Prelude_No._1_in_C_major,_BWV_846.ogg&oldid=642970982) — [CC0-1.0](https://creativecommons.org/publicdomain/zero/1.0/), evaluation
- [Weekly Radio Address, George W. Bush, White House Archives, 15 August 2008](https://commons.wikimedia.org/w/index.php?title=File:George_W._Bush%27s_weekly_address_(August_15,_2008).oga&oldid=1271374778) — [PD-USGov](https://commons.wikimedia.org/wiki/Template:PD-USGov-POTUS), evaluation
- [Satoshi Fujimoto, tiny-voca-ja v4 (F2 and M2), based on tiny-voca by Muhammed Nazeem (https://huggingface.co/n4ze3m/tiny-voca)](https://huggingface.co/gachimoto/tiny-voca-ja/tree/d80f3834c2be696f6419195d5286b4b6cf0dc25d/) — [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0), training
- [HTS voice tohoku-f01, © 2015 Intelligent Communication Network (Ito-Nose) Laboratory, Tohoku University](https://raw.githubusercontent.com/icn-lab/htsvoice-tohoku-f01/8e3306021db135c265f5eda5f062dc489707ddf8/COPYRIGHT.txt) — [CC-BY-4.0](https://creativecommons.org/licenses/by/4.0/), training
