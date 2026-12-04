#!/usr/bin/env python3
"""Create an isolated Compose feature skeleton and register its Gradle module."""
import argparse
import os
from pathlib import Path
import re
import shutil
import sys
import tempfile

KOTLIN_KEYWORDS = frozenset("as break class continue do else false for fun if in interface is null object package return super this throw true try typealias typeof val var when while by catch constructor delegate dynamic field file finally get import init param property receiver set setparam where actual abstract annotation companion const crossinline data enum expect external final infix inline inner internal lateinit noinline open operator out override private protected public reified sealed suspend tailrec vararg".split())


def create_feature(root: Path, name: str) -> Path:
    if not re.fullmatch(r"[a-z][a-z0-9]*", name) or name in KOTLIN_KEYWORDS:
        raise ValueError("Name must be a lowercase Kotlin-safe identifier using letters and digits.")
    root = root.resolve()
    settings = root / "settings.gradle.kts"
    feature_root = root / "feature"
    if settings.is_symlink() or not settings.is_file() or feature_root.is_symlink() or not feature_root.is_dir():
        raise ValueError("Root must contain a regular settings.gradle.kts and feature directory.")
    core_root = root / "core"
    reserved = {"app", "domain", "data", "uikit"}
    if core_root.is_dir():
        reserved.update(path.name for path in core_root.iterdir() if path.is_dir())
    if name in reserved:
        raise ValueError(f"Feature name conflicts with an existing architecture package: {name}")
    destination = feature_root / name
    if destination.exists() or destination.is_symlink():
        raise ValueError(f"Feature already exists: {name}")
    original = settings.read_text(encoding="utf-8")
    module = f":feature:{name}"
    if re.search(rf'["\']{re.escape(module)}["\']', original):
        raise ValueError(f"Module is already registered: {module}")
    title = name[0].upper() + name[1:]
    package = f"com.example.architecture.{name}"
    temp_dir = Path(tempfile.mkdtemp(prefix=f".{name}-", dir=feature_root))
    committed = False
    settings_temp = None
    try:
        source = temp_dir / "src" / "main" / "java" / Path(*package.split("."))
        tests = temp_dir / "src" / "test" / "java" / Path(*package.split("."))
        source.mkdir(parents=True)
        tests.mkdir(parents=True)
        (temp_dir / "build.gradle.kts").write_text('''plugins { alias(libs.plugins.android.library); alias(libs.plugins.compose); alias(libs.plugins.ksp) }
android { namespace = "''' + package + '''"; compileSdk = 37; defaultConfig { minSdk = 26 }; buildFeatures { compose = true }; compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 } }
dependencies { implementation(project(":domain")); implementation(project(":core:foundation")); implementation(project(":ui-kit")); implementation(platform(libs.compose.bom)); implementation(libs.compose.ui); implementation(libs.compose.material3); implementation(libs.lifecycle.viewmodel.compose); implementation(libs.coroutines.core); implementation(libs.hilt.android); ksp(libs.hilt.compiler); testImplementation(libs.junit) }
''', encoding="utf-8")
        (source / f"{title}Feature.kt").write_text(f'''package {package}

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class {title}State(val detailsVisible: Boolean = false)
sealed interface {title}Event {{ data object ToggleDetails : {title}Event }}

@HiltViewModel
class {title}ViewModel @Inject constructor() : ViewModel() {{
    private val mutableState = MutableStateFlow({title}State())
    val state = mutableState.asStateFlow()
    fun onEvent(event: {title}Event) {{
        when (event) {{
            {title}Event.ToggleDetails -> mutableState.value = mutableState.value.copy(detailsVisible = !mutableState.value.detailsVisible)
        }}
    }}
}}

/** Starter screen: replace the example state and event with domain use cases. */
@Composable
fun {title}Screen(state: {title}State, onEvent: ({title}Event) -> Unit) {{
    Column {{
        Text("{title}")
        Button(onClick = {{ onEvent({title}Event.ToggleDetails) }}) {{ Text(if (state.detailsVisible) "Hide details" else "Show details") }}
        if (state.detailsVisible) Text("Replace this starter content with your feature.")
    }}
}}
''', encoding="utf-8")
        (tests / f"{title}ViewModelTest.kt").write_text(f'''package {package}

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class {title}ViewModelTest {{
    @Test fun toggleChangesState() {{
        val model = {title}ViewModel()
        assertFalse(model.state.value.detailsVisible)
        model.onEvent({title}Event.ToggleDetails)
        assertTrue(model.state.value.detailsVisible)
        model.onEvent({title}Event.ToggleDetails)
        assertFalse(model.state.value.detailsVisible)
    }}
}}
''', encoding="utf-8")
        # Prepare the settings file before exposing the new module, then replace it atomically.
        with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=root, prefix=".settings-", delete=False) as out:
            settings_temp = Path(out.name)
            out.write(original.rstrip() + f'\ninclude("{module}")\n')
        os.chmod(settings_temp, settings.stat().st_mode & 0o777)
        # mkdir is exclusive: never replace even an empty directory created by someone else.
        destination.mkdir()
        committed = True
        for child in temp_dir.iterdir():
            os.rename(child, destination / child.name)
        if settings.read_text(encoding="utf-8") != original:
            raise ValueError("Settings changed during generation; retry the command.")
        os.replace(settings_temp, settings)
        settings_temp = None
    except BaseException:
        if committed:
            shutil.rmtree(destination)
        raise
    finally:
        if temp_dir.exists():
            shutil.rmtree(temp_dir)
        if settings_temp is not None:
            settings_temp.unlink(missing_ok=True)
    return destination


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("name", help="lowercase feature name, e.g. profile")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1], help=argparse.SUPPRESS)
    args = parser.parse_args()
    try:
        path = create_feature(args.root, args.name)
    except (OSError, ValueError) as error:
        print(f"Cannot create feature: {error}", file=sys.stderr)
        return 1
    print(f"Created {path}. Add :feature:{args.name} to :app and wire its destination when ready.")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
