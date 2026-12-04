#!/usr/bin/env python3
"""Create a job-handler adapter and an Android test; registration remains explicit."""
import argparse
from pathlib import Path
import re
import sys


def create_handler(root: Path, job_type: str) -> tuple[Path, Path]:
    if not re.fullmatch(r"[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)*", job_type) or len(job_type) > 64:
        raise ValueError("Job type must be uppercase letters and digits separated by single underscores, at most 64 characters.")
    root = root.resolve()
    data = root / "data"
    if data.is_symlink() or not (data / "build.gradle.kts").is_file():
        raise ValueError("Root must contain the data module.")
    # A registered constant should never be silently duplicated.
    for file in (data / "src").rglob("*.kt"):
        if re.search(r'\bconst\s+val\s+[A-Za-z_][A-Za-z0-9_]*\s*=\s*"' + re.escape(job_type) + '"', file.read_text(encoding="utf-8")):
            raise ValueError(f"Job type already exists: {job_type}")
    title = "".join(part.title() for part in job_type.split("_"))
    main_dir = data / "src/main/java/com/example/architecture/data/jobs"
    test_dir = data / "src/androidTest/java/com/example/architecture/data/jobs"
    main = main_dir / f"{title}JobHandler.kt"
    test = test_dir / f"{title}JobHandlerTest.kt"
    for path in (main, test):
        if path.exists() or path.is_symlink():
            raise ValueError(f"Handler file already exists: {path}")
    source = f'''package com.example.architecture.data.jobs

import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.jobs.JobHandler
import com.example.architecture.jobs.JobOutcome

internal const val {job_type}_JOB_TYPE = "{job_type}"

/** Bind the action to a domain use case and validate/decode its payload before use. */
internal class {title}JobHandler(private val action: suspend (ByteArray) -> AppResult<Unit>) : JobHandler {{
    override suspend fun execute(payload: ByteArray): JobOutcome = when (val result = action(payload)) {{
        is AppResult.Success -> JobOutcome.Complete
        is AppResult.Failure -> {{
            val error = result.error
            if (error is AppError.Network && error.retryable) JobOutcome.Retry else JobOutcome.Failed(error)
        }}
    }}
}}
'''
    tests = f'''package com.example.architecture.data.jobs

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.architecture.foundation.AppError
import com.example.architecture.foundation.AppResult
import com.example.architecture.jobs.JobOutcome
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class {title}JobHandlerTest {{
    @Test fun mapsUseCaseResults() = runBlocking {{
        assertEquals(JobOutcome.Complete, {title}JobHandler {{ AppResult.Success(Unit) }}.execute(byteArrayOf()))
        assertEquals(JobOutcome.Retry, {title}JobHandler {{ AppResult.Failure(AppError.Network("OFFLINE", true)) }}.execute(byteArrayOf()))
        val error = AppError.Business("REJECTED")
        assertEquals(JobOutcome.Failed(error), {title}JobHandler {{ AppResult.Failure(error) }}.execute(byteArrayOf()))
    }}
}}
'''
    created = []
    try:
        for directory in (main_dir, test_dir):
            current = data
            for part in directory.relative_to(data).parts:
                current = current / part
                if current.is_symlink():
                    raise ValueError("Handler directories must not be symbolic links.")
                current.mkdir(exist_ok=True)
        for path, contents in ((main, source), (test, tests)):
            with path.open("x", encoding="utf-8") as out:
                created.append(path)
                out.write(contents)
    except BaseException:
        for path in created:
            path.unlink(missing_ok=True)
        raise
    return main, test


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("type", help="uppercase job type, e.g. PURGE_CACHE")
    parser.add_argument("--root", type=Path, default=Path(__file__).resolve().parents[1], help=argparse.SUPPRESS)
    args = parser.parse_args()
    try:
        main_file, test_file = create_handler(args.root, args.type)
    except (OSError, ValueError) as error:
        print(f"Cannot create job handler: {error}", file=sys.stderr)
        return 1
    print(f"Created {main_file} and {test_file}. Bind a domain use case, register it in the relevant worker, and persist its job before scheduling.")
    return 0

if __name__ == "__main__":
    raise SystemExit(main())
