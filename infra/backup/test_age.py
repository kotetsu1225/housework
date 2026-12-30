"""Real age round-trip using an ephemeral synthetic test key; no cloud access."""
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
sys.path.insert(0,str(Path(__file__).resolve().parents[2]/"backend/db/manual/supabase"))
from runner import Config,Runtime

class AgeRoundTrip(unittest.TestCase):
    def test_public_key_encryption_and_separate_private_key_decryption(self):
        with tempfile.TemporaryDirectory(prefix="fixture-age-") as d:
            root=Path(d);key=root/"fixture-key";plain=root/"source";cipher=root/"source.age"
            subprocess.run(["age-keygen","-o",str(key)],check=True,capture_output=True)
            recipient=subprocess.check_output(["age-keygen","-y",str(key)],text=True).strip()
            plain.write_bytes(b"synthetic fixture data only")
            Runtime(Config("fixture","postgres","housework_backup","fixture",recipient,"fixture-private-bucket")).encrypt(plain,cipher)
            self.assertNotIn(plain.read_bytes(),cipher.read_bytes())
            recovered=subprocess.check_output(["age","-d","-i",str(key),str(cipher)])
            self.assertEqual(recovered,plain.read_bytes())

if __name__=="__main__":unittest.main(verbosity=2)
