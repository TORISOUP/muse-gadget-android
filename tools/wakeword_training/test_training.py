"""Offline tests. Set WW_WORK to include compiled host tests."""

import hashlib
import json
import os
import tarfile
import tempfile
import unittest
from contextlib import nullcontext, redirect_stderr
from io import StringIO
from pathlib import Path
from unittest.mock import Mock, patch

import numpy as np
import torch

from additional_speech import english_pairs, extra_recordings, paired_scene, tiny_pairs
from gcp.run_gcp_job import ARTIFACTS, main, package, preflight, recover, run
from mixednet import MixedNet, zeros
from native import Native
from refinement import continuous_logits, hard_negatives, jitter, operating_point, refine
from step1_fetch_and_audit import MANIFEST, cache_fingerprint, check_card, prepare_cache, validate
from step2_synthesize_and_features import SIZE, backgrounds_by_split, decimate, highpass_80hz
from step3_train_and_export import calibrate, wake_loss
from step4_evaluate_and_attribution import compare, evaluate, measure


class Training(unittest.TestCase):
    def test_evaluation_recordings_are_pinned_and_excluded_from_training(self):
        manifest = json.loads(MANIFEST.read_text())
        for name, filename in (("piano", "piano.ogg"), ("address", "address.oga")):
            data = manifest[name]
            validate(name, data)
            entry = data["files"][filename]
            entry["split"] = "train"
            with self.assertRaises(ValueError):
                validate(name, data)
            entry.update(split="eval", url=entry["url"] + ".other")
            with self.assertRaises(ValueError):
                validate(name, data)
        with tempfile.TemporaryDirectory() as tmp:
            card = Path(tmp) / "piano.txt"
            card.write_text("{{cc-by-sa-4.0}}")
            with self.assertRaises(ValueError):
                check_card(card, "CC0-1.0")

    def test_english_pairs_share_prosody_and_exclude_reserved_speakers(self):
        voice = Mock()
        voice.config.sample_rate = 22050
        voice.synthesize.return_value = [Mock(audio_float_array=np.ones(200))]
        files = {"piper": {Path("english.onnx"): "shared"}}
        with (
            patch("piper_tts.PiperVoice", return_value=voice),
            patch("piper_tts.config.PiperConfig.from_dict"),
            patch("pathlib.Path.read_text", return_value="{}"),
            patch("onnxruntime.InferenceSession"),
            patch("additional_speech.paired_scene", return_value=[(None, 35)] * 6) as scenes,
        ):
            ends = [end for _, end in english_pairs(files, None, [])]
        self.assertEqual(ends, ([35] * 6 + [-1] * 6) * 6 * 144)
        calls = voice.synthesize.call_args_list
        self.assertEqual({call.args[1].speaker_id for call in calls}, set(range(256, 400)))
        for i in range(0, len(calls), 2):
            self.assertIs(calls[i].args[1], calls[i + 1].args[1])
            self.assertEqual(scenes.call_args_list[i].args[3], scenes.call_args_list[i + 1].args[3])

    def test_standby_preserves_word_timing_after_noise_history(self):
        native = Mock()
        native.features.side_effect = lambda pcm: np.arange((len(pcm) - 320) // 160)
        audio = np.sin(np.arange(12000) / 20)
        clips = list(paired_scene(audio, 24000, [np.ones(SIZE)], 17, native))
        self.assertEqual(len(clips), 6)
        for i, (frames, end) in enumerate(clips):
            pcm = native.features.call_args_list[i].args[0]
            self.assertEqual(len(frames), 225)
            self.assertTrue(0 < end < 70)
            if i in (1, 4):
                self.assertEqual(len(pcm), SIZE + 32000)
                self.assertGreater(np.std(pcm[:32000]), 1)
                np.testing.assert_array_equal(frames, np.arange(200, 425))
            else:
                self.assertEqual(len(pcm), SIZE)

    def test_tohoku_is_training_only_and_checks_the_publisher_credit(self):
        data = json.loads(MANIFEST.read_text())["tohoku"]
        validate("tohoku", data)
        for field, value in (("license", "MIT"), ("url", data["url"] + "master/")):
            with self.assertRaisesRegex(ValueError, "Tohoku"):
                validate("tohoku", {**data, field: value})
        data["files"]["tohoku-f01-neutral.htsvoice"]["split"] = "eval"
        with self.assertRaisesRegex(ValueError, "Tohoku"):
            validate("tohoku", data)
        with tempfile.TemporaryDirectory() as tmp:
            notice = Path(tmp) / "COPYRIGHT.txt"
            notice.write_text("Creative Commons Attribution 4.0 license (CC-BY 4.0)")
            check_card(notice, "CC-BY-4.0")
            notice.write_text("CC BY-NC 4.0")
            with self.assertRaisesRegex(ValueError, "Tohoku"):
                check_card(notice, "CC-BY-4.0")

    def test_tiny_voca_is_japanese_training_only(self):
        data = json.loads(MANIFEST.read_text())["tiny_voca"]
        validate("tiny_voca", data)
        with self.assertRaisesRegex(ValueError, "Tiny Voca"):
            validate("tiny_voca", {**data, "license": "MIT"})
        data["files"]["onnx/model.onnx"]["split"] = "eval"
        with self.assertRaisesRegex(ValueError, "Tiny Voca"):
            validate("tiny_voca", data)
        with tempfile.TemporaryDirectory() as tmp:
            model = Path(tmp) / "model.onnx"
            config = {"frontend": "oj-en-1", "step": 174000, "voices": ["F2", "F3"]}
            model.with_suffix(".json").write_text(json.dumps(config))
            with self.assertRaisesRegex(ValueError, "Unexpected Tiny Voca"):
                next(tiny_pairs({"tiny_voca": {model: "train"}}, None, []))

    def test_tiny_voca_matching_scenes_and_opposite_labels(self):
        with tempfile.TemporaryDirectory() as tmp:
            model = Path(tmp) / "model.onnx"
            config = {
                "frontend": "oj-en-1",
                "step": 174000,
                "voices": ["F2", "M2"],
                "symbols": ["<bos>", "<eos>", "h", "eɪ", "i", "<sp>", "m", "j", "ɯᵝ", "z", "n", "s", "."],
                "sample_rate": 24000,
            }
            model.with_suffix(".json").write_text(json.dumps(config))
            native = Mock()
            native.features.side_effect = lambda x: x
            with patch("onnxruntime.InferenceSession") as engine:
                engine.return_value.run.return_value = (np.ones((1, 12000)), None)
                examples = tiny_pairs({"tiny_voca": {model: "train"}}, native, [np.ones(SIZE)])
                good, bad = [[next(examples) for _ in range(6)] for _ in range(2)]
                for (x, e), (y, f) in zip(good, bad, strict=True):
                    np.testing.assert_array_equal(x, y)
                    self.assertGreater(e, 0)
                    self.assertEqual(f, -1)
                a, b = [call.args[1] for call in engine.return_value.run.call_args_list]
                self.assertFalse(np.array_equal(a["tokens"], b["tokens"]))
                for key in ("voice", "pitch_range", "pitch_shift", "speed"):
                    np.testing.assert_array_equal(a[key], b[key])

    def test_musan_only_lists_public_domain_backgrounds(self):
        with tempfile.TemporaryDirectory() as tmp:
            card = Path(tmp) / "LICENSE"
            card.write_text("CC BY-SA 4.0")
            with self.assertRaisesRegex(ValueError, "MUSAN noise license"):
                check_card(card, "Public-Domain")
            annotation = Path(tmp) / "ANNOTATIONS"
            annotation.write_text("Background noises:\nnoise-free-sound-0001\n")
            check_card(annotation, "Public-Domain", ["LICENSE", "ANNOTATIONS", "noise-free-sound-0001.wav"])
            with self.assertRaisesRegex(ValueError, "Unlisted MUSAN"):
                check_card(annotation, "Public-Domain", ["noise-free-sound-0002.wav"])

    def test_background_recording_stays_in_one_split(self):
        def samples(path):
            for index in range(11):
                yield np.full(2 * SIZE, index + (100 if path == "test" else 0), np.float32)

        with patch("step2_synthesize_and_features.corpus", samples):
            data = backgrounds_by_split({"fleurs": {"dev": "train", "test": "eval"}})
        self.assertEqual([clip[0] for clip in data["calibration"]], [0, 0, 10, 10])
        self.assertEqual({clip[0] for clip in data["train"]}, set(range(1, 10)))
        self.assertEqual({clip[0] for clip in data["eval"]}, set(range(100, 111)))

    def test_speech_for_refinement_is_separate_from_the_baseline_and_test_sets(self):
        manifest = json.loads(MANIFEST.read_text())
        files = {
            name: {Path(k): v["split"] for k, v in manifest[name]["files"].items() if v["split"] != "license"}
            for name in ("fleurs", "librispeech_asr", "ami")
        }
        with patch("additional_speech.corpus", side_effect=lambda p: [p] * 2):
            rows = list(extra_recordings(files))
        self.assertEqual(len(rows), 18)
        for source, role, path in rows:
            self.assertIn(role, ("train", "calibration"))
            self.assertIn("train", str(path))
            self.assertNotEqual(files[source][path], "eval")
        self.assertEqual([r for n, r, p in rows if n == "fleurs"], ["calibration", "train"] * 2)
        with patch("step2_synthesize_and_features.corpus", return_value=[]) as decoded:
            backgrounds_by_split(files)
        self.assertEqual(
            {call.args[0].name for call in decoded.call_args_list}, {"dev.tar.gz", "test.tar.gz"}
        )

    def test_adjustment_uses_both_near_misses_and_ordinary_speech(self):
        examples = [(lang, target, None) for lang in ("ja", "en") for target in (True, False)]
        logits = torch.tensor([8.0, 1.0, 7.0, 0.0])[:, None].expand(4, 75)
        background = torch.full((1, 75), -20.0)
        result = operating_point(logits, examples, background, [], None)
        self.assertEqual(result["ja_recall"], 1)
        self.assertEqual(result["en_recall"], 1)
        self.assertEqual(result["ja_near"], 0)
        self.assertEqual(result["en_near"], 0)
        self.assertEqual(result["background_accepts"], 0)
        noisy = operating_point(logits, examples, background + 24, [], None)
        self.assertLess(noisy["bias"], result["bias"])
        self.assertEqual(noisy["background_accepts"], 0)

    def test_validation_budget_allows_one_crossing_in_ten_hours(self):
        rows = [(lang, positive, None) for lang in ("ja", "en") for positive in (True, False)]
        logits = torch.tensor([15.0, -12.0, 16.0, -12.0])[:, None].expand(4, 5)
        background = torch.full((16_000, 5), -12.0)
        background[0].fill_(4)
        background[1].fill_(2)
        result = operating_point(logits, rows, background, [], None)
        self.assertEqual(result["window_hours"], 10)
        self.assertEqual(result["background_accepts"], 1)
        self.assertEqual(result["en_recall"], 1)

    def test_continuous_blocks_retain_history_at_every_stride_phase(self):
        from step3_train_and_export import batch

        frames = np.random.default_rng(92).integers(-128, 128, size=(225 * 161, 40), dtype=np.int8)
        model = MixedNet().eval()
        with torch.no_grad():
            for offset in range(3):
                x = frames[offset:]
                scores = continuous_logits(model, x, "cpu")
                features = torch.from_numpy(x).transpose(0, 1)[None, :, :, None]
                expected = model.logits(batch(features, slice(None), "cpu"))[0]
                torch.testing.assert_close(scores, expected)

    def test_worst_alignment_limits_the_bias(self):
        examples = [(lang, target, None) for lang in ("ja", "en") for target in (True, False)]
        logits = torch.tensor([8.0, -12.0, 7.0, -12.0])[:, None].expand(-1, 75)
        noise = torch.full((8, 75), -12.0)
        streams = [torch.full((75,), -12.0) for _ in range(3)]
        streams[-1][30:35] = 1.0
        native = Mock()
        native.wakes.side_effect = lambda values, cutoff: int(np.mean(values[30:35]) > cutoff)
        stats = operating_point(logits, examples, noise, streams, native)
        self.assertEqual(stats["bias"], -2.375)
        self.assertEqual(stats["phase_wakes"], [0, 0, 0])
        self.assertEqual(stats["ja_recall"], 1)

    def test_pair_refinement_trains_with_the_streaming_layout(self):
        model = MixedNet().eval()
        rng = np.random.default_rng(42)
        x = rng.integers(-128, 128, (12, 225, 40), dtype=np.int8)
        features = torch.from_numpy(x).transpose(1, 2).unsqueeze(-1)
        ends = torch.tensor([55] * 6 + [-1] * 6)
        updated = refine(model, features, ends, x, "cpu", 1, list(zip(x, ends.tolist())))
        self.assertFalse(updated.training)
        self.assertFalse(torch.equal(updated.head.weight, model.head.weight))
        self.assertEqual(updated.logits(features.float()).shape, (12, 75))

    def test_vtlp_jitter_and_wake_loss_and_hard_negatives(self):
        rng = np.random.default_rng(7)
        x = torch.from_numpy(rng.uniform(0, 26, (6, 40, 225, 1)).astype(np.float32))
        ends = torch.tensor([50, 55, -1, -1, -2, -2])
        warped = jitter(x, ends)
        self.assertEqual(warped.shape, x.shape)
        self.assertGreaterEqual(warped.min().item(), 0.0)
        self.assertLessEqual(warped.max().item(), 26.0)

        logits = torch.zeros((6, 75), requires_grad=True)
        loss = wake_loss(logits, ends, pair_count=1)
        loss.backward()
        self.assertTrue(torch.isfinite(loss))
        self.assertTrue(torch.isfinite(logits.grad).all())

        # Verify 80 Hz HPF suppresses DC offset while passing 1 kHz speech energy.
        t = np.arange(16000) / 16000.0
        dc_plus_tone = 1000.0 + 500.0 * np.sin(2 * np.pi * 1000.0 * t)
        filtered = highpass_80hz(dc_plus_tone)
        self.assertLess(abs(float(np.mean(filtered[1600:]))), 1.0)
        self.assertGreater(float(np.std(filtered[1600:])), 300.0)

        # Verify continuous hard-negative mining preserves full 225-frame history.
        bg = rng.integers(-128, 128, (6, 225, 40), dtype=np.int8)
        mined = hard_negatives(MixedNet().eval(), bg, "cpu", count=2)
        self.assertEqual(mined.shape, (2, 225, 40))
        self.assertEqual(mined.dtype, np.int8)

    def test_average_wake_budget_across_alignments(self):
        examples = [(lang, target, None) for lang in ("ja", "en") for target in (True, False)]
        logits = torch.tensor([8.0, -12.0, 7.0, -12.0])[:, None].expand(-1, 5)
        noise = torch.full((8, 5), -12.0)
        # 10.8 hours per stream: 0.48/h permits 5 wakes per phase, but 0.40/h mean permits at most 12 total.
        steps = int(10.8 * 3600 / 0.03)
        streams = [torch.full((steps,), -12.0) for _ in range(3)]
        native = Mock()
        native.wakes.side_effect = lambda values, cutoff: 5 if float(values[0]) > cutoff else 0
        for s in streams:
            s[0] = 0.0
        stats = operating_point(logits, examples, noise, streams, native)
        self.assertEqual(stats["phase_wakes"], [0, 0, 0])

    def test_piper_license_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            card = Path(tmp) / "MODEL_CARD"
            card.write_text("* License: CC BY-NC 4.0\n")
            for license_id in ("CC BY-NC 4.0", "CC BY 4.0"):
                with self.assertRaisesRegex(ValueError, "license mismatch"):
                    check_card(card, license_id)

    def test_fleurs_both_languages_counted(self):
        files = {"fleurs": {Path(code, "audio/test.tar.gz"): "eval" for code in ("ja_jp", "en_us")}}
        native = Mock()
        native.runner.return_value = nullcontext(lambda pcm, reset: np.array([1.0]))
        native.wakes.return_value = 1
        with (
            patch("step4_evaluate_and_attribution.digest", return_value="test"),
            patch("step4_evaluate_and_attribution.corpus", return_value=[np.zeros(16000)]),
            patch("step4_evaluate_and_attribution.RATE", 16000 / 36000),
        ):
            result = measure(native, None, [], files, False)
        self.assertEqual(result["negative_hours"], 20)
        self.assertEqual(result["curve"][0]["false_wakes_per_hour"], 0.1)
        self.assertEqual(set(result["seconds"]), {"fleurs/ja_jp/test.tar.gz", "fleurs/en_us/test.tar.gz"})

    def test_default_counts_separate_speakers_conditions_and_near_misses(self):
        native = Mock()
        native.runner.return_value = nullcontext(lambda pcm: pcm)
        native.wakes.side_effect = lambda scores, cutoff: int(scores[0] > cutoff)
        clips = [
            ("ja", True, "kokoro", "a", "ヘイミューズ", "clean", [0.23]),
            ("ja", True, "kokoro", "a", "ヘイミューズ", "room", [0.22]),
            ("ja", False, "kokoro", "b", "ヘイ", "room", [0.6]),
        ]
        with patch("step4_evaluate_and_attribution.digest", return_value="test"):
            report = measure(native, None, clips, {}, True)
        self.assertEqual(report["default_by_voice"]["kokoro/a"]["ja_recall"], {"accepted": 1, "total": 2})
        room = report["default_by_condition"]["room"]
        self.assertEqual(room["ja_recall"], {"accepted": 0, "total": 1})
        self.assertEqual(room["ja_near_miss_rate"], {"accepted": 1, "total": 1})

    def test_allowlist(self):
        manifest = json.loads(MANIFEST.read_text())
        for key, data in manifest.items():
            validate(key, data)
        for bad in ("CC-BY-SA-4.0", "CC-BY-NC-4.0", "GPL", "unknown"):
            with self.assertRaises(ValueError):
                validate("kokoro", {**manifest["kokoro"], "license": bad})
        with self.assertRaises(ValueError):
            validate("kokoro", {**manifest["kokoro"], "url": "https://example.com/"})
        with tempfile.TemporaryDirectory() as tmp:
            card = Path(tmp) / "README.md"
            card.write_text("---\nlicense: [cc-by-4.0, cc-by-nc-4.0]\n---")
            with self.assertRaises(ValueError):
                check_card(card, "CC-BY-4.0")

    def test_mixednet(self):
        torch.manual_seed(29)
        model = MixedNet().eval()
        self.assertEqual(sum(p.numel() for p in model.parameters()), 11089)
        self.assertEqual(sum(x.numel() for x in zeros(torch.int8)), 2160)
        x = torch.rand(1, 40, 150, 1)
        expected = model.logits(x).sigmoid()
        model.fold()
        history = zeros()
        out = []
        for frame in x.split(3, 2):
            p, *history = model(frame, *history)
            out.append(p)
        torch.testing.assert_close(torch.cat(out, 1), expected)

    def test_bias_limits_near_misses(self):
        model = MixedNet().eval()
        features = np.full((225, 40), -128, np.int8)
        calibrate(model, [(lang, pos, features) for lang in ("ja", "en") for pos in (True, False)], "cpu")
        scores = model.logits(torch.zeros(1, 40, 225, 1)).sigmoid()
        self.assertLessEqual(scores.unfold(1, 5, 1).mean(-1).max().item(), 0.22)

    def test_capture(self):
        # int16 output of resample24_to_16.h and resample48_to_16.h at 52b34b19.
        # A periodic ramp hits exact half-integers, sensitive to the order of summation.
        for rate, expected in (
            (24000, "b589bd8e21f7a0332d7c0dda979c5031858cc01693aeb0675a5c9ad46e779b12"),
            (48000, "9afef3b973f9b0bc74fb827f72dd52e38a95a950376ec526c78da26e6f48f9a7"),
        ):
            y = decimate(np.ones(rate), rate)
            self.assertEqual(len(y), 16000)
            np.testing.assert_allclose(y[128:], 1)
            x = np.random.default_rng(29).integers(-32768, 32768, rate + 1, dtype=np.int16)
            pcm = np.clip(np.rint(decimate(x, rate)), -32768, 32767).astype("<i2")
            self.assertEqual(hashlib.sha256(pcm.tobytes()).hexdigest(), expected)

    def test_recommendation_requires_japanese_gain_without_regression(self):
        curve = [
            {
                "cutoff": x,
                "false_wakes_per_hour": 0.4,
                "en_recall": 0.8,
                "ja_recall": 0.25,
                "en_near_miss_rate": 0.1,
                "ja_near_miss_rate": 0.1,
            }
            for x in (0.13, 0.22, 0.26)
        ]
        for changes in (
            {"en_recall": 0.7, "ja_recall": 1.0},
            {"en_recall": 1.0},
            {"false_wakes_per_hour": 0.5, "ja_recall": 1.0},
            {"ja_near_miss_rate": 0.2, "ja_recall": 1.0},
        ):
            result = compare({"curve": curve}, {"curve": [{**curve[0], **changes}]})
            self.assertEqual(result, {"low": None, "default": None, "high": None})
        better = [{**row, "ja_recall": 0.8} for row in curve]
        result = compare({"curve": curve}, {"curve": better})
        self.assertEqual(result, {"low": 0.26, "default": 0.22, "high": 0.13})

    def test_export_keeps_the_runner_contract_and_credits_every_voice(self):
        manifest = json.loads(MANIFEST.read_text())
        files = {
            key: {Path(p): f["split"] for p, f in dataset["files"].items() if f["split"] != "license"}
            for key, dataset in manifest.items()
        }
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            upstream = folder / "upstream.pte"
            original = dict.fromkeys(("format", "executorch", "frontend", "input", "output", "detector"))
            original.update(schema_version=2, architecture={}, state_bytes=2160, state_contract="int8")
            upstream.with_suffix(".json").write_text(json.dumps(original))
            candidate = folder / "bilingual.pte"
            candidate.write_bytes(b"model")
            measured = {"pte_sha256": hashlib.sha256(candidate.read_bytes()).hexdigest()}
            with (
                patch("step4_evaluate_and_attribution.measure", return_value=measured),
                patch("step4_evaluate_and_attribution.compare", return_value={}),
            ):
                evaluate(None, upstream, candidate, [(np.zeros(SIZE),)], files, False, {}, folder)
            model = json.loads(candidate.with_suffix(".json").read_text())
            self.assertEqual(model["state_bytes"], 2160)
            self.assertEqual(model["state_contract"], "int8")
            self.assertEqual(model["pte_sha256"], measured["pte_sha256"])
            self.assertFalse(model["smoke"])
            credits = (folder / "ATTRIBUTION.md").read_text()
            self.assertIn("training, calibration, evaluation", credits)
            self.assertNotIn(", shared", credits)
            self.assertIn("HTS voice tohoku-f01", credits)
            self.assertIn("/COPYRIGHT.txt)", credits)
            for path in files["piper"]:
                if path.suffix == ".onnx":
                    self.assertIn(f"[{path.stem}]", credits)

    @unittest.skipUnless(os.getenv("WW_WORK"), "native library required")
    def test_detector(self):
        native = Native(Path(os.environ["WW_WORK"]))
        self.assertEqual(native.wakes([1] * 4, 0.22), 0)
        self.assertEqual(native.wakes([0.25] * 5, 0.25), 0)
        self.assertEqual(native.wakes([1] * 65, 0.22), 1)
        self.assertEqual(native.wakes([1] * 100, 0.22), 2)
        self.assertEqual(native.features(np.zeros(32000, np.int16)).shape, (198, 40))


class Cloud(unittest.TestCase):
    def test_insufficient_or_expiring_credit_never_calls_gcloud(self):
        with tempfile.TemporaryDirectory() as tmp, patch("subprocess.check_output") as invoke:
            base = ["run_gcp_job.py", "--project", "example-project", "--output", tmp, "--approved"]
            for flags in (
                [],
                ["--available-credit-jpy", "1499", "--credit-expiry", "2099-12-31"],
                ["--available-credit-jpy", "5000", "--credit-expiry", "2020-01-01"],
            ):
                with (
                    patch("sys.argv", base + flags),
                    redirect_stderr(StringIO()) as error,
                    self.assertRaises(SystemExit),
                ):
                    main()
                self.assertIn("credit", error.getvalue())
            invoke.assert_not_called()
            self.assertFalse((Path(tmp) / "launch.json").exists())

    def test_duplicate_launch_blocked_after_uncertain_result(self):
        with tempfile.TemporaryDirectory() as tmp:
            args = [
                "run_gcp_job.py",
                "--project",
                "example-project",
                "--output",
                tmp,
                "--approved",
                "--available-credit-jpy",
                "5000",
                "--credit-expiry",
                "2099-12-31",
            ]
            with (
                patch("sys.argv", args),
                patch("gcp.run_gcp_job.preflight"),
                patch("gcp.run_gcp_job.run", side_effect=TimeoutError) as launch,
                patch("subprocess.check_output", return_value=""),
                patch("signal.signal"),
            ):
                with self.assertRaises(TimeoutError):
                    main()
                with self.assertRaises(FileExistsError):
                    main()
                launch.assert_called_once()

    def test_server_already_deleted_vm(self):
        gc = Mock(return_value="")
        gc.project = "test-project"
        with patch("gcp.run_gcp_job.recover") as recover_results:
            run(gc, Path("."), "ww-test", "gpu", "g2-standard-8", 600)
        calls = [c.args for c in gc.call_args_list]
        self.assertIn("--instance-termination-action=DELETE", calls[4])
        self.assertIn("--boot-disk-auto-delete", calls[4])
        self.assertFalse(any(call[:3] == ("compute", "instances", "delete") for call in calls))
        recover_results.assert_called_once()

    def test_lost_create_response_still_deletes_vm(self):
        def invoke(*args):
            if args[:3] == ("compute", "instances", "create"):
                raise TimeoutError
            return "RUNNING"

        gc = Mock(side_effect=invoke)
        gc.project = "test-project"
        with self.assertRaises(TimeoutError):
            run(gc, Path("."), "ww-test", "gpu", "g2-standard-8", 600)
        calls = [c.args for c in gc.call_args_list]
        self.assertEqual(calls[-3][:3], ("compute", "instances", "delete"))

    def test_preview_never_calls_gcloud(self):
        with tempfile.TemporaryDirectory() as tmp, patch("subprocess.check_output") as invoke:
            with patch("sys.argv", ["run_gcp_job.py", "--project", "example-project", "--output", tmp]):
                main()
            invoke.assert_not_called()

    def test_package(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for mode in ("cpu", "gpu"):
                _, minutes = package(directory, "ww-test", mode)
                script = (directory / "startup.sh").read_text()
                self.assertIn(f"shutdown -P +{minutes - 3}", script)
                self.assertIn("trap finish EXIT", script)
                self.assertIn("poweroff", script)
                self.assertIn(hashlib.sha256((directory / "input.tgz").read_bytes()).hexdigest(), script)
                with tarfile.open(directory / "input.tgz") as archive:
                    self.assertTrue({"refinement.py", "additional_speech.py"} <= set(archive.getnames()))
                    self.assertTrue(
                        all(m.isfile() and "/" not in m.name.replace("c_ext/", "") for m in archive)
                    )

    def test_quota_zero(self):
        for region, total, used, blocked in (
            (0, 0, 0, "NVIDIA_L4_GPUS"),
            (1, 0, 0, "GPUS_ALL_REGIONS"),
            (1, 1, 1, "GPUS_ALL_REGIONS"),
        ):
            responses = [
                "True",
                json.dumps({"quotas": [{"metric": "NVIDIA_L4_GPUS", "limit": region, "usage": 0}]}),
                json.dumps({"quotas": [{"metric": "GPUS_ALL_REGIONS", "limit": total, "usage": used}]}),
            ]
            gc = Mock(side_effect=responses)
            gc.project = "test-project"
            with self.assertRaisesRegex(RuntimeError, blocked):
                preflight(gc, "gpu")

    def test_recovery(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for filename in ARTIFACTS:
                (directory / filename).write_text("0")
            for valid in (True, False):
                sha = hashlib.sha256(b"0" if valid else b"1").hexdigest()
                (directory / "SHA256SUMS").write_text("".join(f"{sha}  {n}\n" for n in ARTIFACTS))
                with tarfile.open(directory / "results.tgz", "w:gz") as archive:
                    for filename in ARTIFACTS | {"SHA256SUMS"}:
                        archive.add(directory / filename, arcname=filename)
                if valid:
                    recover(directory)
                else:
                    with self.assertRaises(ValueError):
                        recover(directory)

    def test_cleanup_on_error(self):
        gc = Mock(return_value="TERMINATED")
        gc.project = "test-project"
        with (
            patch("gcp.run_gcp_job.recover", side_effect=RuntimeError("failed")),
            self.assertRaisesRegex(RuntimeError, "failed"),
        ):
            run(gc, Path("."), "ww-test", "gpu", "g2-standard-8", 600)
        calls = [c.args for c in gc.call_args_list]
        self.assertIn("--max-run-duration=600m", calls[4])
        self.assertEqual(calls[-3][:3], ("compute", "instances", "delete"))
        self.assertEqual(calls[-2][:3], ("iam", "service-accounts", "delete"))
        self.assertEqual(calls[-1], ("storage", "rm", "--recursive", "gs://ww-test"))

    def test_cache_fingerprint_validation(self):
        self.assertIsNone(prepare_cache(None))
        with tempfile.TemporaryDirectory() as tmp:
            cache_dir = Path(tmp) / "cache"
            self.assertEqual(prepare_cache(cache_dir), cache_dir)
            meta = json.loads((cache_dir / "cache_meta.json").read_text())
            self.assertEqual(meta["fingerprint"], cache_fingerprint())
            # Matching fingerprint allows reuse even with artifacts present.
            (cache_dir / "step2_v2.pkl").write_bytes(b"ok")
            self.assertEqual(prepare_cache(cache_dir), cache_dir)
            # Mismatched fingerprint is rejected.
            (cache_dir / "cache_meta.json").write_text(json.dumps({"fingerprint": "stale"}))
            with self.assertRaisesRegex(ValueError, "fingerprint mismatch"):
                prepare_cache(cache_dir)
            # Existing artifacts without cache_meta.json are also rejected.
            (cache_dir / "cache_meta.json").unlink()
            with self.assertRaisesRegex(ValueError, "missing cache_meta.json"):
                prepare_cache(cache_dir)
