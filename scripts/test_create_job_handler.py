import tempfile
import unittest
from pathlib import Path
from create_job_handler import create_handler


class CreateJobHandlerTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        (self.root / "data/src/main/java").mkdir(parents=True)
        (self.root / "data/build.gradle.kts").write_text("")

    def tearDown(self):
        self.temp.cleanup()

    def test_creates_handler_and_integration_test(self):
        main, test = create_handler(self.root, "PURGE_CACHE")
        self.assertIn('PURGE_CACHE_JOB_TYPE = "PURGE_CACHE"', main.read_text())
        self.assertIn("class PurgeCacheJobHandler", main.read_text())
        self.assertIn("mapsUseCaseResults", test.read_text())
        with self.assertRaises(ValueError):
            create_handler(self.root, "PURGE_CACHE")

    def test_rejects_invalid_or_existing_type(self):
        for name in ("", "SYNC__JOBS", "lower", "../EVIL", "_A", "A_", "A" * 65):
            with self.subTest(name=name), self.assertRaises(ValueError):
                create_handler(self.root, name)
        (self.root / "data/src/main/java/existing.kt").write_text('internal const val CURRENT = "SYNC_LOCATIONS"\n')
        with self.assertRaises(ValueError):
            create_handler(self.root, "SYNC_LOCATIONS")

    def test_symlinked_parent_is_not_followed(self):
        foreign = self.root / "foreign"
        foreign.mkdir()
        (self.root / "data/src/main/java/com").symlink_to(foreign, target_is_directory=True)
        with self.assertRaises(ValueError):
            create_handler(self.root, "PURGE_CACHE")
        self.assertEqual([], list(foreign.iterdir()))

    def test_does_not_overwrite_or_leave_partial_source(self):
        main, test = create_handler(self.root, "PURGE_CACHE")
        main.unlink()
        with self.assertRaises(ValueError):
            create_handler(self.root, "PURGE_CACHE")
        self.assertFalse(main.exists())
        self.assertTrue(test.exists())


if __name__ == "__main__":
    unittest.main()
