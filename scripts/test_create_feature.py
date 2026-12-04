import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from create_feature import create_feature


class CreateFeatureTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        (self.root / "feature").mkdir()
        self.settings = self.root / "settings.gradle.kts"
        self.original = 'rootProject.name = "Test"\ninclude(":app")\n'
        self.settings.write_text(self.original)

    def tearDown(self):
        self.directory.cleanup()

    def test_generates_registered_feature_and_test(self):
        feature = create_feature(self.root, "profile2")
        self.assertTrue((feature / "build.gradle.kts").is_file())
        source = feature / "src/main/java/com/example/architecture/profile2/Profile2Feature.kt"
        test = feature / "src/test/java/com/example/architecture/profile2/Profile2ViewModelTest.kt"
        self.assertIn("class Profile2ViewModel", source.read_text())
        self.assertIn("toggleChangesState", test.read_text())
        self.assertEqual(self.original + 'include(":feature:profile2")\n', self.settings.read_text())

    def test_invalid_names_do_not_change_project(self):
        for name in ("", "class", "when", "app", "data", "domain", "uikit", "my-feature", "../app", "Profile", "1profile", "a\nb"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                create_feature(self.root, name)
        self.assertEqual(self.original, self.settings.read_text())
        self.assertEqual([], list((self.root / "feature").iterdir()))

    def test_existing_directory_and_registration_are_preserved(self):
        existing = self.root / "feature" / "profile"
        existing.mkdir()
        marker = existing / "keep"
        marker.write_text("existing")
        with self.assertRaises(ValueError):
            create_feature(self.root, "profile")
        self.assertEqual("existing", marker.read_text())
        self.settings.write_text(self.original + 'include(":feature:other")\n')
        with self.assertRaises(ValueError):
            create_feature(self.root, "other")
        self.assertFalse((self.root / "feature" / "other").exists())

    def test_settings_write_failure_rolls_back_generated_module(self):
        with patch("create_feature.os.replace", side_effect=OSError("write failed")):
            with self.assertRaises(OSError):
                create_feature(self.root, "profile")
        self.assertEqual(self.original, self.settings.read_text())
        self.assertEqual([], list((self.root / "feature").iterdir()))
        self.assertEqual([], list(self.root.glob(".settings-*")))

    def test_core_package_name_is_reserved(self):
        (self.root / "core" / "network").mkdir(parents=True)
        with self.assertRaises(ValueError):
            create_feature(self.root, "network")
        self.assertEqual(self.original, self.settings.read_text())

    def test_symlinked_feature_root_is_rejected(self):
        (self.root / "feature").rmdir()
        (self.root / "feature").symlink_to(self.root, target_is_directory=True)
        with self.assertRaises(ValueError):
            create_feature(self.root, "profile")
        self.assertEqual(self.original, self.settings.read_text())


if __name__ == "__main__":
    unittest.main()
