"""Offline tests: fake device, synthetic samples only."""
import hashlib
import io
import tempfile
import unittest
import wave
from pathlib import Path
from collect_test_audio import collect, sample_info


class SampleTransfer(unittest.TestCase):
    def setUp(self):
        self.name = "voice_1797712345678_L10_media.wav"
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        b = io.BytesIO()
        with wave.open(b,"wb") as raw:
            raw.setparams((2,2,16000,0,"NONE","NONE"))
            raw.writeframes(bytes(3200))
        self.data = b.getvalue()
        self.hash = hashlib.sha256(self.data).hexdigest()
        self.removed = []

    def invoke(self, op, path):
        if op == "sha256sum":
            return f"{self.hash}  {path}\n".encode()
        if op == "cat":
            return self.data
        if op == "rm":
            self.removed.append(path)
            return b""
        raise AssertionError(op)

    def test_verified_only(self):
        self.assertTrue(collect(self.invoke,self.root,self.name))
        archived = next(self.root.rglob("*.wav")).name
        self.assertEqual(sample_info(archived).groups(), sample_info(self.name).groups())
        self.assertFalse(collect(self.invoke, self.root, archived, True))
        self.assertEqual(self.removed,[])
        self.assertTrue(collect(self.invoke,self.root,self.name,True))
        self.assertEqual(len(self.removed),1)
        self.assertEqual(next(self.root.rglob("*.wav")).read_bytes(),self.data)

    def test_partial_and_invalid(self):
        for name in (self.name[:-3]+"part","../"+self.name,"junk.wav","voice_*.wav"):
            self.assertFalse(collect(self.invoke,self.root,name,True))
        self.data = self.data[:-10]
        with self.assertRaises(ValueError):
            collect(self.invoke,self.root,self.name,True)
        self.assertEqual(self.removed,[])

    def test_damaged_copy_preserves_original(self):
        collect(self.invoke,self.root,self.name)
        next(self.root.rglob("*.wav")).write_bytes(bytes(90))
        with self.assertRaises(Exception):
            collect(self.invoke,self.root,self.name,True)
        self.assertEqual(self.removed,[])

    def test_source_changed_during_copy_keeps_original(self):
        def changing(op, path):
            if op == "cat":
                self.hash = "0" * 64
            return self.invoke(op,path)
        with self.assertRaises(ValueError):
            collect(changing,self.root,self.name,True)
        self.assertEqual(self.removed,[])

    def test_malformed_audio_with_valid_digest_is_not_removed(self):
        self.data = bytes(200)
        self.hash = hashlib.sha256(self.data).hexdigest()
        with self.assertRaises(wave.Error):
            collect(self.invoke,self.root,self.name,True)
        self.assertFalse(list(self.root.rglob("*.part")))
        self.assertEqual(self.removed,[])


if __name__ == "__main__":
    unittest.main()
