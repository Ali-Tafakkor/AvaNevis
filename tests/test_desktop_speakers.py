import re
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import numpy as np
import app as product
from diarization import apply_edits, build_conversation, conversation_plain, conversation_lines, single_speaker
from meeting_lab.fusion import group_words, review_attribution, review_pairs
from meeting_lab import nemotron


class SpeakerCacheTests(unittest.TestCase):
    def test_strongly_negative_logits_do_not_overflow_the_next_window(self):
        def inference(_outputs, tensors):
            size = tensors["attention_mask"].shape[1]
            logits = np.zeros((1, size * 8, 8), np.float32)
            logits[:, :, 0] = -1000
            logits[:, :, 1] = 1000
            return logits, np.zeros((1, size, 512), np.float32), np.zeros((1, 512), np.float32)

        with patch.object(nemotron.rt, "InferenceSession") as session, \
                patch.object(nemotron, "compress", wraps=nemotron.compress) as compress:
            session.return_value.run.side_effect = inference
            engine = nemotron.create_engine(Path("."), threads=1)
            with np.errstate(over="raise", invalid="raise"):
                result = engine(np.zeros(2800 * 160, np.float32))
        self.assertEqual(result.shape, (2800, 8))
        self.assertTrue(np.all(result[:, 0] == -1000))
        self.assertTrue(np.all(result[:, 1] == 1000))
        compress.assert_called_once()
        probabilities = compress.call_args.args[1]
        self.assertTrue(np.all(np.isfinite(probabilities)))
        self.assertTrue(np.all(probabilities[:, 0] < 1e-30))
        self.assertTrue(np.all(probabilities[:, 1] == 1))
        self.assertTrue(np.all(probabilities[:, 2:] == .5))


class ConversationTests(unittest.TestCase):
    def setUp(self):
        self.words = [
            dict(text="سلام", start=0., end=.5), dict(text="دنیا", start=.5, end=1.),
            dict(text="!", start=1., end=1.1, join=True), dict(text="بله", start=2., end=2.6),
            dict(text="خیر", start=2.7, end=3.1)]
        self.analysis = {"turns": [(0, 1.1, 0), (2, 2.6, 1), (2.7, 3.1, 2), (0, .2, 3)]}
        self.groups = group_words([dict(w, speaker=s, flags=[]) for w, s in zip(self.words,[0,0,0,1,2])])
        self.base = build_conversation(self.analysis, self.groups, self.words)
        self.original = conversation_plain(self.base)

    def change(self, convo, kind, **kwargs):
        return apply_edits(convo, dict(kind=kind, **kwargs), re.compile(r"[\x00-\x08]"), self.words)

    def test_lecture_and_ceiling_keep_all_words(self):
        lecture = single_speaker(self.words)
        self.assertEqual(conversation_plain(lecture), self.original)
        self.assertEqual(len(lecture["speakers"]), 1)
        self.assertEqual(lecture["engine"], "single")
        limited = build_conversation(self.analysis, self.groups, self.words, 2)
        self.assertEqual(len(limited["speakers"]), 4)
        self.assertEqual(conversation_plain(limited), self.original)
        self.assertEqual(limited["rows"][-1]["detected"], "s3")
        self.assertIn("limit", limited["rows"][-1]["flags"])
        self.assertIsNone(limited["rows"][-1]["speaker"])

    def test_atomic_merges_undo_redo_and_export(self):
        c = self.change(self.base, "merge", speakers=["s2","s3"], target="s1")
        self.assertEqual(len(c["merges"]), 2)
        c = self.change(c, "rename", speaker="s1", name="سخن‌ران")
        self.assertTrue(all("سخن‌ران" in line for line in conversation_lines(c)))
        first = self.change(c, "undo")
        restored = self.change(first, "undo")
        self.assertEqual(restored["merges"], [])
        for key in ("speakers", "rows", "turns"):
            self.assertEqual(restored[key], self.base[key])
        self.assertEqual(self.change(restored,"redo")["merges"], first["merges"])
        changed = self.change(restored, "merge", speaker="s1", target="s2")
        self.assertFalse(changed["redo_steps"])
        for bad in (["s3","s3"],["s3","s2"],["s1"],[None],[]):
            with self.assertRaises(ValueError):
                self.change(changed, "merge", speakers=bad, target="s2")

    def test_split_reassign_and_undo(self):
        c = self.change(self.base, "split", row="w0", offset=1)
        self.assertEqual(c["rows"][1]["text"], "دنیا!")
        self.assertEqual(c["rows"][1]["start"], .5)
        self.assertEqual(conversation_plain(c), self.original)
        c = self.change(c,"add",name="مهمان")
        c = self.change(c,"rows",rows={"w1":{"speaker":"s5"},"w3":{"speaker":"s5"}})
        self.assertEqual(sum("مهمان" in line for line in conversation_lines(c)), 2)
        for _ in range(3):
            c = self.change(c, "undo")
        self.assertEqual(c["rows"], self.base["rows"])
        self.assertEqual(c["speakers"], self.base["speakers"])
        c = self.change(c, "redo")
        self.assertEqual(conversation_plain(c), self.original)
        edited = self.change(c, "rows", rows={"w1":{"text":"ویرایش"}})
        with self.assertRaises(ValueError):
            self.change(edited,"split",row="w1",offset=1)
        with self.assertRaises(ValueError):
            self.change(c,"split",row="w1",offset=True)

    def test_legacy_chain_is_reversible_and_long_overlap_is_preserved(self):
        legacy = dict(self.base, merges=[["s3","s2"],["s2","s1"]])
        self.assertEqual(self.change(self.change(legacy,"undo"),"undo")["merges"], [])
        tracks = np.zeros((1200, 2), dtype=bool)
        tracks[:,0] = tracks[400:890,1] = True
        word = dict(start=4.4,end=4.7,speaker=1,candidates=[1,0],flags=["overlap"])
        self.assertEqual(review_attribution([word],dict(active=tracks)), [word])

    def test_overlapping_alias_vs_real_short_answer(self):
        tracks = np.zeros((500,3), dtype=bool)
        tracks[:400,0] = tracks[180:260,1] = tracks[410:,2] = True
        aligned = [dict(start=1.9,end=2.1,speaker=1,candidates=[1,0],flags=["overlap"]),
                   dict(start=4.1,end=4.9,speaker=2,candidates=[2],flags=[])]
        res = review_attribution(aligned, dict(active=tracks))
        self.assertEqual([w["speaker"] for w in res], [0,2])
        self.assertEqual(res[0]["detected"], 1)
        self.assertEqual(aligned[0]["speaker"], 1)
        voices = Mock()
        voices.encode.return_value = np.ones(1)
        # Two long isolated samples with identical mock embeddings, but
        # 110 frames of actual overlap must block the suggestion.
        tracks[:,:] = False
        tracks[:300,0] = tracks[190:,1] = True
        self.assertEqual(review_pairs(np.ones(80000), dict(active=tracks), voices), [])
        tracks[:,:] = False
        tracks[:230,0] = tracks[235:,1] = True
        self.assertEqual(review_pairs(np.ones(80000),dict(active=tracks),voices), [{"first":0,"second":1}])

    def test_exit_refuses_active_recording_and_waits_for_download(self):
        client = product.app.test_client()
        setup = Mock()
        setup.status.return_value = {"state":"ready"}
        updater = Mock()
        updater.public.return_value = {"state":"downloading"}
        with patch.object(product,"PRODUCT_HOME","qa"), patch.object(product,"stopping",False), \
                patch.object(product,"model_setup",setup), patch.object(product,"updater",updater), \
                patch.dict(product.jobs,{},clear=True), patch.object(product.threading,"Timer") as timer:
            product.jobs["one"] = {"status":"transcribing", "live_input":object()}
            self.assertTrue(client.post("/api/exit",json={"confirmed":True}).json["wait_for_save"])
            product.jobs.clear()
            self.assertTrue(client.post("/api/exit",json={"confirmed":True}).json["wait_for_save"])
            updater.control.assert_called_once_with("pause")
            timer.assert_not_called()
            self.assertFalse(product.stopping)

    def test_editor_api_handles_revisions_and_keeps_stack_internal(self):
        job = dict(id="test",conversation=self.base,words=self.words,edit_revision=0,status="completed",transcript=self.original)
        client = product.app.test_client()
        url = "/api/jobs/test/diarization"
        with patch.object(product,"DIARIZATION_PRODUCT",True),patch.dict(product.jobs,{"test":job}),patch.object(product,"persist_job"):
            self.assertEqual(len(client.get(url+"?row_words=w0").json["words"]),3)
            payload = {"revision":0,"operation":{"kind":"split","offset":1,"row":"w0"}}
            answer = client.put(url,json=payload)
            self.assertEqual(answer.status_code,200)
            self.assertTrue(answer.json["conversation"]["can_undo"])
            self.assertNotIn("undo_steps", answer.json["conversation"])
            self.assertEqual(client.put(url,json=payload).status_code,409)
            self.assertEqual(client.post(url,json={"speaker_limit":9}).status_code,400)
