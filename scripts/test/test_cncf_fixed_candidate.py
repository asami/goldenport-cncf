"""Executable input/collection examples for the fixed candidate tooling."""

import importlib.util
import json
from pathlib import Path
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "cncf-fixed-candidate.py"
SPEC = importlib.util.spec_from_file_location("cncf_fixed_candidate", SCRIPT)
CANDIDATE = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CANDIDATE)


class FixedCandidateEvidenceSpec(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.addCleanup(self.temporary.cleanup)
        self.task = Path(self.temporary.name).resolve()
        self.candidate = self.task / "candidate"
        self.target = self.candidate / "target"
        self.scala = self.target / "scala/Information.scala"
        self.scala.parent.mkdir(parents=True)
        self.scala.write_text("class Information\n")
        self.provenance = self.target / "cozy/generation-provenance.json"
        self.provenance.parent.mkdir()
        self.relative = self.scala.relative_to(self.candidate).as_posix()
        self.version = "0.5.6-qualification.123"
        self.model = "org.simplemodeling:simplemodeling-model_3:0.2.2-fixed"
        self.evidence = {"fixedCozyVersion":"0.3.3-fixed", "sourceSha256":{self.relative:CANDIDATE.file_hash(self.scala)}}
        self.manifest = {"schemaVersion":"cozy.generation-provenance.v1",
                         "source":{"identity":CANDIDATE.INFORMATION},"target":{"cncfVersion":self.version},
                         "generator":{"cozyVersion":"0.3.3-fixed","simpleModelingModelVersion":"0.2.2-fixed"},
                         "output":{"artifacts":[{"path":self.relative}]}}
        self.provenance.write_text(json.dumps(self.manifest))

    def test_only_exact_inventory_is_selected(self):
        # Given a provenance inventory and its independently retained digest.
        # When candidate source inputs are resolved.
        selected = self.select()
        # Then the identical source is selected exactly once.
        self.assertEqual(selected, {self.relative:self.scala})

    def test_missing_changed_or_extra_scala_is_refused(self):
        # Given an otherwise valid retained inventory.
        # When each kind of file drift is applied.
        for drift in ("missing", "changed", "extra"):
            with self.subTest(drift=drift):
                extra = self.scala.with_name("Extra.scala")
                if drift == "missing":
                    self.scala.unlink()
                elif drift == "changed":
                    self.scala.write_text("class Replacement\n")
                else:
                    extra.write_text("class Extra\n")
                # Then the prior inventory must not qualify.
                with self.assertRaisesRegex(ValueError, "inventory differs|SHA-256 mismatch"):
                    self.select()
                self.scala.write_text("class Information\n")
                extra.unlink(missing_ok=True)

    def test_symlink_is_refused_even_if_it_contains_the_same_bytes(self):
        # Given identical bytes reachable outside the candidate source directory.
        external = self.task / "external.scala"
        external.write_bytes(self.scala.read_bytes())
        self.scala.unlink()
        self.scala.symlink_to(external)
        # When the candidate selector is used, then the symlink must be refused.
        with self.assertRaisesRegex(ValueError, "Symlink"):
            self.select()

    def test_disagreeing_provenance_is_refused(self):
        # Given valid bytes and provenance for a different fixed target.
        self.manifest["target"]["cncfVersion"] = "0.5.6-other"
        self.provenance.write_text(json.dumps(self.manifest))
        # When the original target is requested, then the provenance is rejected.
        with self.assertRaisesRegex(ValueError, "provenance does not match"):
            self.select()

    def test_provenance_cannot_repeat_a_scala_path(self):
        # Given a retained digest but the same file recorded twice.
        self.manifest["output"]["artifacts"] *= 2
        self.provenance.write_text(json.dumps(self.manifest))
        # When selecting the files, then the inventory must fail closed.
        with self.assertRaisesRegex(ValueError, "Provenance inventory differs"):
            self.select()

    def test_one_directory_is_available_per_candidate_version(self):
        # Given the selected task and a fixed coordinate.
        module = CANDIDATE.MODULE + ":" + self.version
        # When the version's own candidate destination is selected, then it is accepted.
        CANDIDATE.candidate_directory(self.task, self.task / "cncf-fixed-delivery" / f"candidate-{self.version}", module)
        # Other paths cannot serve as another destination for the same coordinate.
        with self.assertRaisesRegex(ValueError, "single path"):
            CANDIDATE.candidate_directory(self.task, self.task / "another", module)
        with self.assertRaisesRegex(ValueError, "outside"):
            CANDIDATE.path_under(self.task.parent / "unowned", self.task, "new")

    def test_invalid_relative_paths_and_duplicate_json_members_are_refused(self):
        # Given ambiguous input spelling.
        # When a path or JSON member is decoded, then it is rejected.
        for path in ("../x", "x/../../y", "x//y", "x/.git/z", "/x"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                CANDIDATE.relative_path(path)
        self.provenance.write_text('{"target":1,"target":2}')
        with self.assertRaisesRegex(ValueError, "Duplicate JSON field"):
            CANDIDATE.read_json(self.provenance)

    def test_unlisted_sbt_input_is_refused_before_build(self):
        # Given a private product copy with one trusted build file.
        build = self.task / "build"
        build.mkdir()
        main = build / "build.sbt"
        main.write_text("version := \"1.0\"\n")
        expected = {"build.sbt": CANDIDATE.file_hash(main)}
        CANDIDATE.check_product_copy(build, expected, built=False)
        # When an additional executable build definition appears, refuse it.
        project = build / "project"
        project.mkdir()
        (project / "Unlisted.scala").write_text("object Unlisted\n")
        with self.assertRaisesRegex(ValueError, "Product build-input inventory differs"):
            CANDIDATE.check_product_copy(build, expected, built=False)

    def test_collection_detects_artifact_substitution(self):
        # Given artifact digests emitted by a completed build for its manifest.
        artifact = self.task / "candidate.jar"
        artifact.write_bytes(b"compiled artifact")
        digest = CANDIDATE.file_hash(artifact)
        manifest_sha = "a" * 64
        stdout = (f"CNCF-CANDIDATE-OUTPUT jar {digest} {manifest_sha}\n"
                  f"CNCF-CANDIDATE-OUTPUT pom {'b' * 64} {manifest_sha}\n"
                  f"CNCF-CANDIDATE-OUTPUT classpath {'c' * 64} {manifest_sha}\n")
        recorded = CANDIDATE.emitted_artifacts(stdout, manifest_sha)
        CANDIDATE.verify(artifact, recorded["jar"])
        # When the package is substituted after the run, collection must fail.
        artifact.write_bytes(b"substituted artifact")
        with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
            CANDIDATE.verify(artifact, recorded["jar"])
        with self.assertRaisesRegex(ValueError, "does not prove"):
            CANDIDATE.emitted_artifacts(stdout, "c" * 64)

    def select(self):
        return CANDIDATE.generated_inputs(self.provenance, self.evidence, self.task, self.version, self.model)


if __name__ == "__main__":
    unittest.main()
