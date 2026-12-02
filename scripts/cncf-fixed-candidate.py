#!/usr/bin/env python3
"""Prepare and collect an isolated CNCF library candidate for pair qualification."""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import tempfile
from xml.etree import ElementTree
from zipfile import ZipFile

MODULE = "org.goldenport:goldenport-cncf_3"
FIXED_LIBRARIES = ("org.goldenport:goldenport-core_3", "org.simplemodeling:simplemodeling-model_3")
PRODUCT_PATHS = ("build.sbt", ".jvmopts", "project", "src/main")
BUILD_OUTPUTS = (Path("target"), Path("project/target"), Path("project/project/target"))
HELPER = "CncfFixedCandidateBuild.scala"
INFORMATION = "src/main/cozy/information.cml"
DESCRIPTOR = "META-INF/cncf/runtime.yaml"
SCHEMA = "cncf.fixed-candidate-build.v1"
POM_NS = {"m": "http://maven.apache.org/POM/4.0.0"}


def require(condition, problem):
    if not condition:
        raise ValueError(problem)


def git(root, *args):
    return subprocess.check_output(["git", "-C", str(root), *args])


def canonical(path, kind):
    path = Path(path)
    require(path.is_absolute() and path.resolve(strict=kind != "new") == path, f"Noncanonical path: {path}")
    if kind == "directory":
        require(path.is_dir(), f"Not a directory: {path}")
    elif kind == "file":
        require(path.is_file(), f"Not a regular file: {path}")
    return path


def relative_path(value):
    path = PurePosixPath(value)
    require(path.parts and not path.is_absolute() and path.as_posix() == value and
            all(part not in ("..", ".git") for part in path.parts) and
            not any(char in value for char in "\\:\t\r\n\x00"),
            f"Invalid relative path: {value!r}")
    return path


def path_under(path, root, kind="file"):
    selected = canonical(path, kind)
    require(root in selected.parents, f"Path outside {root}: {selected}")
    return selected


def file_hash(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def verify(path, expected):
    require(re.fullmatch(r"[a-f0-9]{64}", expected), f"Invalid expected SHA-256: {path}")
    require(file_hash(path) == expected, f"SHA-256 mismatch: {path}")
    return path


def unique_object(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "Duplicate JSON field")
    return result


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=unique_object)


def write_json(path, value):
    with path.open("x", encoding="utf-8") as stream:
        json.dump(value, stream, ensure_ascii=False, indent=2)
        stream.write("\n")


def coordinate(value):
    parts = value.split(":")
    require(len(parts) == 3 and all(re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", p) for p in parts)
            and "snapshot" not in parts[2].lower(), f"Expected a fixed Maven coordinate: {value}")
    return tuple(parts)


def maven_path(maven, value):
    group, artifact, version = coordinate(value)
    require(all(group.split(".")), f"Invalid Maven group: {group}")
    return maven.joinpath(*group.split("."), artifact, version), f"{artifact}-{version}"


def pom(path):
    require(b"<!DOCTYPE" not in path.read_bytes(), f"Unexpected POM document type: {path}")
    root = ElementTree.parse(path).getroot()
    def fields(element):
        return tuple(element.findtext("m:" + key, namespaces=POM_NS)
                     for key in ("groupId", "artifactId", "version"))
    return fields(root), [fields(x) for x in root.findall("m:dependencies/m:dependency", POM_NS)]


def check_pom(path, module, expected):
    actual, dependencies = pom(path)
    require(actual == coordinate(module), f"POM coordinate differs: {path}")
    require(all(version and "snapshot" not in version.lower() for _, _, version in dependencies),
            f"Unfixed dependency in POM: {path}")
    for dependency in expected:
        wanted = coordinate(dependency)
        require([entry for entry in dependencies if entry[:2] == wanted[:2]] == [wanted],
                f"POM dependency differs: {dependency}")


def checkout(root):
    path = canonical(root, "directory")
    require(git(path, "rev-parse", "--show-toplevel").decode().strip() == str(path),
            f"Expected Git checkout root: {path}")
    return path


def selection(args):
    source = checkout(Path(__file__).resolve().parent.parent)
    owner = checkout(args.owner)
    require(owner != source, "Candidate build owner must differ from the product checkout")
    task = path_under(args.task_root, owner / "target", "directory")
    output = path_under(args.output, task, "new")
    require(output.parent.is_dir(), "Candidate output parent must exist")
    require(re.fullmatch(r"[a-f0-9]{40}", args.commit) and re.fullmatch(r"[a-f0-9]{40}", args.tree),
            "Select a full Git commit and tree")
    require(git(source, "rev-parse", f"{args.commit}^{{tree}}").decode().strip() == args.tree,
            "Selected commit does not have the expected tree")
    git(source, "merge-base", "--is-ancestor", args.commit, "HEAD")
    return source, owner, task, output


def generator_inputs(lock, evidence, task):
    module = coordinate(lock["coordinate"])
    require(module == ("org.simplemodeling", "cozy_2.12", evidence["fixedCozyVersion"]),
            "Fixed Cozy identity differs")
    require(re.fullmatch(r"[a-f0-9]{40}", lock["buildSource"]), "Cozy source commit missing")
    cozy_pom = verify(path_under(lock["pom"]["path"], task), lock["pom"]["sha256"])
    require(pom(cozy_pom)[0] == module and
            file_hash(cozy_pom) == evidence["fixedCozyPomSha256"], "Fixed Cozy POM differs")
    ordered = verify(path_under(lock["classpath"], task), lock["classpathSha256"])
    paths = ordered.read_text(encoding="utf-8").strip().split(os.pathsep)
    dependencies = lock["dependencies"]
    require(paths and len(set(paths)) == len(paths) and paths == [entry["path"] for entry in dependencies],
            "Generator classpath does not match its complete ordered lock")
    require(dependencies[0]["sha256"] == evidence["fixedCozyJarSha256"], "Fixed Cozy JAR differs")
    for entry in dependencies:
        jar = canonical(entry["path"], "file")
        require(jar.suffix == ".jar" and jar.stat().st_size == entry["size"], f"Invalid generator JAR: {jar}")
        if entry["privateCopy"] or "snapshot" in entry["source"].lower():
            path_under(jar, task)
        else:
            require(not any(part.lower() == "local" for part in jar.parts),
                    f"Mutable generator dependency must have a private copy: {jar}")
        verify(jar, entry["sha256"])


def generated_inputs(provenance, evidence, task, version, model):
    root = provenance.parent.parent.parent
    require(provenance == root / "target/cozy/generation-provenance.json", "Unexpected provenance path")
    manifest = read_json(provenance)
    require(manifest["schemaVersion"] == "cozy.generation-provenance.v1" and
            manifest["source"]["identity"] == INFORMATION and manifest["target"]["cncfVersion"] == version and
            manifest["generator"]["cozyVersion"] == evidence["fixedCozyVersion"] and
            manifest["generator"]["simpleModelingModelVersion"] == coordinate(model)[2],
            "Generated source provenance does not match the selected build")
    hashes = evidence["sourceSha256"]
    listed = [item["path"] for item in manifest["output"]["artifacts"] if item["path"].endswith(".scala")]
    require(listed and len(listed) == len(hashes) and set(listed) == set(hashes),
            "Provenance inventory differs from the retained SHA-256 inventory")
    target = path_under(root / "target", task, "directory")
    require(not any(p.is_symlink() for p in target.rglob("*")), "Symlink in candidate output")
    actual = {p.relative_to(root).as_posix() for p in target.rglob("*.scala")}
    require(actual == set(hashes), "Candidate Scala inventory differs")
    return {name: verify(path_under(root / relative_path(name), target), value)
            for name, value in hashes.items()}


def product_files(source, commit, destination=None):
    files = {}
    tree = git(source, "ls-tree", "-r", "-z", commit, "--", *PRODUCT_PATHS)
    with subprocess.Popen(["git", "-C", str(source), "cat-file", "--batch"],
                          stdin=subprocess.PIPE, stdout=subprocess.PIPE) as objects:
        for entry in tree.rstrip(b"\0").split(b"\0"):
            metadata, rawname = entry.split(b"\t", 1)
            mode, kind, oid = metadata.split()
            name = relative_path(rawname.decode("utf-8"))
            require(kind == b"blob" and mode in (b"100644", b"100755"), f"Nonregular product input: {name}")
            objects.stdin.write(oid + b"\n")
            objects.stdin.flush()
            header = objects.stdout.readline().split()
            require(header[:2] == [oid, b"blob"] and len(header) == 3, f"Missing product blob: {name}")
            count = int(header[2])
            data = objects.stdout.read(count)
            require(len(data) == count and objects.stdout.read(1) == b"\n", f"Incomplete product blob: {name}")
            if destination is not None:
                out = destination / name
                out.parent.mkdir(parents=True, exist_ok=True)
                with out.open("xb") as stream:
                    stream.write(data)
            files[name.as_posix()] = hashlib.sha256(data).hexdigest()
        objects.stdin.close()
        require(objects.wait() == 0, "Could not read committed product inputs")
    return files


def check_product_copy(build, expected, built):
    actual = set()
    for folder, dirs, files in os.walk(build):
        root = Path(folder).relative_to(build)
        for directory in dirs[:]:
            member = Path(folder) / directory
            require(not member.is_symlink(), f"Symlink in product copy: {member}")
            if built and root / directory in BUILD_OUTPUTS:
                dirs.remove(directory)
        for file in files:
            actual.add((root / file).as_posix())
    require(actual == set(expected), "Product build-input inventory differs")
    for name, digest in expected.items():
        verify(path_under(build / relative_path(name), build), digest)


def input_manifest(product, scala, dependencies, descriptor):
    lines = []
    for scope, entries in (("product", product), ("scala", scala),
                           ("dependency", dependencies), ("descriptor", {"runtime.yaml": descriptor})):
        lines.extend(f"{scope}\t{name}\t{digest}\n" for name, digest in sorted(entries.items()))
    return "".join(lines).encode("utf-8")


def sbt_arguments(output, requested, core, model, manifest_sha256):
    resolver = json.dumps((output / "maven").as_uri())
    return [
        "--batch", f'set version := "{coordinate(requested)[2]}"',
        f'set resolvers += "CNCF candidate inputs" at {resolver}',
        'set libraryDependencies ~= (_.map(m => '
        f'if (m.organization == "org.goldenport" && m.name == "goldenport-core") m.withRevision("{coordinate(core)[2]}") '
        f'else if (m.organization == "org.simplemodeling" && m.name == "simplemodeling-model") m.withRevision("{coordinate(model)[2]}") else m))',
        "set generateInformationCmlModel := CncfFixedCandidateBuild.sources(baseDirectory.value, "
        f'(Compile / dependencyClasspath).value.files, generateCncfRuntimeDescriptor.value, "{manifest_sha256}")',
        'set Compile / packageBin := CncfFixedCandidateBuild.recordArtifact("jar", '
        f'(Compile / packageBin).value, "{manifest_sha256}")',
        f'set makePom := CncfFixedCandidateBuild.recordArtifact("pom", makePom.value, "{manifest_sha256}")',
        "Compile / packageBin", "makePom",
    ]


def copy_verified(source, destination, sha):
    destination.parent.mkdir(parents=True, exist_ok=True)
    with source.open("rb") as src, destination.open("xb") as dest:
        shutil.copyfileobj(src, dest)
    verify(destination, sha)


def candidate_directory(task, output, module):
    version = coordinate(module)[2]
    require(output == task / "cncf-fixed-delivery" / f"candidate-{version}",
            "Select the version's single path under the task's cncf-fixed-delivery directory")


def prepare(args):
    source, owner, task, output = selection(args)
    require(not output.exists(), "Candidate output already exists")
    requested = MODULE + ":" + args.version
    candidate_directory(task, output, requested)
    preflight = verify(path_under(args.preflight, task), args.preflight_sha256)
    lock = verify(path_under(args.generator_lock, task), args.generator_lock_sha256)
    provenance = verify(path_under(args.provenance, task), args.provenance_sha256)
    evidence = read_json(preflight)
    require(evidence["canonicalCncfSource"] == args.commit and
            hashlib.sha256(git(source, "show", f"{args.commit}:{INFORMATION}")).hexdigest()
            == evidence["informationCmlSha256"], "Committed Information input differs")
    lock_data = read_json(lock)
    require(path_under(lock_data["preflight"], task) == preflight, "Generator lock selects a different preflight")
    generator_inputs(lock_data, evidence, task)
    dependencies = {":".join(coordinate(dep["coordinate"])[:2]):dep for dep in evidence["fixedDependencies"]}
    require(len(evidence["fixedDependencies"]) == 2 and set(dependencies) == set(FIXED_LIBRARIES),
            "Expected exactly one fixed Core and one fixed Model")
    core, model = (dependencies[name]["coordinate"] for name in FIXED_LIBRARIES)
    generated = generated_inputs(provenance, evidence, task, args.version, model)
    descriptor = verify(path_under(evidence["candidateCncfDescriptor"], task), evidence["candidateCncfDescriptorSha256"])
    descriptor_lines = descriptor.read_text().splitlines()
    require([x for x in descriptor_lines if x.startswith("module:")] == [f"module: {requested}"] and
            [x for x in descriptor_lines if x.startswith("version:")] == [f"version: {args.version}"],
            "Candidate descriptor coordinate differs")
    occupied, _ = maven_path(output.parent / "maven", requested)
    require(not occupied.exists(), f"Candidate coordinate already exists: {requested}")

    with tempfile.TemporaryDirectory(prefix=".cncf-candidate-", dir=output.parent) as scratch:
        temporary = Path(scratch) / "candidate"
        build = temporary / "source"
        product = product_files(source, args.commit, build)
        require(product[INFORMATION] == evidence["informationCmlSha256"], "Exported CML differs")
        helper = source / "scripts" / HELPER
        helpersha = file_hash(helper)
        copy_verified(helper, build / "project" / helper.name, helpersha)
        product[f"project/{helper.name}"] = helpersha
        for name, path in generated.items():
            copy_verified(path, temporary / "inputs/generated" / name, evidence["sourceSha256"][name])
        copy_verified(descriptor, temporary / "inputs/runtime.yaml", evidence["candidateCncfDescriptorSha256"])
        copy_verified(provenance, temporary / "inputs/generation-provenance.json", args.provenance_sha256)
        locked = {}
        for module, expect in ((core, []), (model, [core])):
            directory, basename = maven_path(temporary / "maven", module)
            artifacts = dependencies[":".join(coordinate(module)[:2])]["files"]
            for ext in ("jar", "pom"):
                entry = artifacts[ext]
                artifact = path_under(entry["path"],task)
                require(artifact.name == f"{basename}.{ext}", f"Fixed artifact filename differs: {artifact}")
                copy_verified(artifact, directory / artifact.name, entry["sha256"])
            check_pom(directory / f"{basename}.pom", module, expect)
            locked[f"{basename}.jar"] = artifacts["jar"]["sha256"]
        manifest = input_manifest(product, evidence["sourceSha256"], locked, evidence["candidateCncfDescriptorSha256"])
        manifest_sha = hashlib.sha256(manifest).hexdigest()
        (temporary / "inputs/build-inputs.tsv").write_bytes(manifest)
        argv = sbt_arguments(output, requested, core, model, manifest_sha)
        plan = {"schema":SCHEMA, "ownerRepository":str(owner),"sourceRepository":str(source),"sourceCommit":args.commit,
                "sourceTree":args.tree,"buildDirectory":str(output / "source"),"copiedPaths":sorted(product),
                "logicalSbtArgv":argv,"coordinate":requested,"fixedLibraries":[core, model],
                "buildInputManifestSha256":manifest_sha,
                "toolSha256":{f"scripts/{HELPER}":helpersha, "scripts/cncf-fixed-candidate.py":file_hash(Path(__file__))},
                "productSha256":product,"generatedSha256":evidence["sourceSha256"],"descriptorSha256":evidence["candidateCncfDescriptorSha256"],
                "informationCmlSha256":evidence["informationCmlSha256"],
                "preflight":{"path":str(preflight),"sha256":args.preflight_sha256},
                "generatorLock":{"path":str(lock),"sha256":args.generator_lock_sha256},
                "provenance":{"path":str(provenance),"sha256":args.provenance_sha256}}
        write_json(temporary / "plan.json", plan)
        require(not output.exists(), "Candidate output already exists")
        temporary.rename(output)
    print(output / "plan.json")


def recorded_execution(receipt, plan):
    result = read_json(receipt)
    intake = read_json(canonical(receipt.with_name("command-execution-intake.json"), "file"))["request"]
    attempt = intake["attempt"]
    require(result["completion"] == "terminal" and result["outcome"] == "success" and result["exit_code"] == 0 and
            result["request"] == intake["reference"] and result["attempt"] == attempt["reference"] and
            result["runner"] == intake["runner"], "Candidate terminal build receipt differs")
    private = attempt["task_private_build"]
    require(attempt["logical_sbt_argv"] == plan["logicalSbtArgv"] and private["directory"] == plan["buildDirectory"] and
            private["owner_repository"] == plan["ownerRepository"] and private["source_repository"] == plan["sourceRepository"] and
            private["source_commit"] == plan["sourceCommit"] and private["provenance_path"] == str(Path(plan["buildDirectory"]).parent / "plan.json") and
            any("process terminated; serialization=sbt-native" in s for s in result["completion_evidence"]),
            "Build receipt does not identify this candidate invocation")
    return result


def verified_plan(args, built):
    source, owner, task, output = selection(args)
    plan = read_json(canonical(output / "plan.json", "file"))
    candidate_directory(task, output, plan["coordinate"])
    build = path_under(output / "source", output, "directory")
    require(plan["schema"] == SCHEMA and (plan["sourceCommit"], plan["sourceTree"]) == (args.commit, args.tree) and
            (plan["sourceRepository"], plan["ownerRepository"], plan["buildDirectory"]) ==
            (str(source), str(owner), str(build)), "Candidate plan identity differs")
    require(":".join(coordinate(plan["coordinate"])[:2]) == MODULE, "Unexpected CNCF output module")
    expected = product_files(source, args.commit)
    require(set(plan["toolSha256"]) == {"scripts/cncf-fixed-candidate.py", f"scripts/{HELPER}"},
            "Candidate tool inventory differs")
    for name, digest in plan["toolSha256"].items():
        verify(path_under(source / relative_path(name), source), digest)
    expected[f"project/{HELPER}"] = plan["toolSha256"][f"scripts/{HELPER}"]
    require(plan["productSha256"] == expected and plan["copiedPaths"] == sorted(expected),
            "Product inventory does not match the retained Git commit and tool")
    check_product_copy(build, expected, built)
    preflight = plan["preflight"]
    evidence = read_json(verify(path_under(preflight["path"], task), preflight["sha256"]))
    require(evidence["sourceSha256"] == plan["generatedSha256"] and
            evidence["candidateCncfDescriptorSha256"] == plan["descriptorSha256"], "Candidate preflight differs")
    ordered = [item["coordinate"] for name in FIXED_LIBRARIES for item in evidence["fixedDependencies"]
               if item["coordinate"].rsplit(":", 1)[0] == name]
    require(len(ordered) == 2 and ordered == plan["fixedLibraries"], "Fixed dependency inventory differs")
    locked = {maven_path(output, item["coordinate"])[1] + ".jar": item["files"]["jar"]["sha256"]
              for item in evidence["fixedDependencies"]}
    manifest = input_manifest(expected, plan["generatedSha256"], locked, plan["descriptorSha256"])
    manifest_sha = hashlib.sha256(manifest).hexdigest()
    require(manifest_sha == plan["buildInputManifestSha256"] and
            plan["logicalSbtArgv"] == sbt_arguments(output, plan["coordinate"], *ordered, manifest_sha),
            "Candidate build arguments or input manifest differ")
    verify(path_under(output / "inputs/build-inputs.tsv", output), manifest_sha)
    generated = path_under(output / "inputs/generated", output, "directory")
    require({p.relative_to(generated).as_posix() for p in generated.rglob("*") if p.is_file() or p.is_symlink()}
            == set(plan["generatedSha256"]), "Copied Scala inventory differs")
    for name, digest in plan["generatedSha256"].items():
        verify(path_under(generated / relative_path(name), generated), digest)
    for key in ("generatorLock", "provenance"):
        verify(path_under(plan[key]["path"], task), plan[key]["sha256"])
    verify(path_under(output / "inputs/generation-provenance.json", output), plan["provenance"]["sha256"])
    verify(path_under(output / "inputs/runtime.yaml", output), plan["descriptorSha256"])
    maven = path_under(output / "maven", output, "directory")
    for item in evidence["fixedDependencies"]:
        directory, stem = maven_path(maven, item["coordinate"])
        for ext in ("jar", "pom"):
            verify(path_under(directory / f"{stem}.{ext}", maven), item["files"][ext]["sha256"])
    return plan, evidence, output


def verify_prepared(args):
    _, _, output = verified_plan(args, built=False)
    print(output / "plan.json")


def emitted_artifacts(log, manifest_sha):
    markers = re.findall(r"^(?:\[info\] )?CNCF-CANDIDATE-OUTPUT (jar|pom|classpath) ([a-f0-9]{64}) ([a-f0-9]{64})$",
                         log, flags=re.MULTILINE)
    require(len(markers) == 3 and {kind for kind, _, _ in markers} == {"jar", "pom", "classpath"} and
            all(bound == manifest_sha for _, _, bound in markers),
            "SBT output does not prove the candidate artifacts and classpath for this input manifest")
    return {kind: artifact for kind, artifact, _ in markers}


def collect(args):
    plan, evidence, output = verified_plan(args, built=True)
    build = output / "source"
    receipt = canonical(args.command_receipt, "file")
    result = recorded_execution(receipt,plan)
    stdout = canonical(result["stdout_path"], "file")
    require(stdout == receipt.with_name("stdout.txt"), "Build stdout does not belong to the receipt")
    sealed = emitted_artifacts(stdout.read_text(encoding="utf-8"), plan["buildInputManifestSha256"])
    descriptor = output / "inputs/runtime.yaml"
    maven = path_under(output / "maven", output, "directory")
    destination, basename = maven_path(maven,plan["coordinate"])
    path_under(destination,maven,"new")
    require(not destination.exists(), "Candidate coordinate already exists")
    artifacts = {}
    for ext in ("jar","pom"):
        matches = list((build / "target").glob(f"scala-*/{basename}.{ext}"))
        require(len(matches)==1, f"Expected one built {ext} for {basename}")
        artifacts[ext] = verify(path_under(matches[0], build), sealed[ext])
    check_pom(artifacts["pom"],plan["coordinate"],plan["fixedLibraries"])
    with ZipFile(artifacts["jar"]) as jar:
        require(jar.namelist().count(DESCRIPTOR)==1 and jar.read(DESCRIPTOR)==descriptor.read_bytes(),
                "Packaged CNCF runtime descriptor differs")
    classpath = verify(path_under(build / "target/candidate-dependencies.tsv", build), sealed["classpath"])
    resolved = {}
    for line in classpath.read_text().splitlines():
        path, digest = line.split("\t")
        file = verify(canonical(path, "file"), digest)
        resolved.setdefault(file.name, []).append(digest)
    locked = {dep["coordinate"]: dep["files"] for dep in evidence["fixedDependencies"]}
    require(set(locked) == set(plan["fixedLibraries"]), "Fixed dependency inventory differs")
    for module, dependencies in locked.items():
        directory, stem = maven_path(maven, module)
        for ext in ("jar", "pom"):
            verify(path_under(directory / f"{stem}.{ext}", maven), dependencies[ext]["sha256"])
        require(resolved.get(f"{stem}.jar") == [dependencies["jar"]["sha256"]],
                f"Candidate compiler dependency differs: {module}")

    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".collect-",dir=destination.parent) as scratch:
        staged = Path(scratch) / "artifacts"
        delivered = {}
        for ext, path in artifacts.items():
            digest = sealed[ext]
            copy_verified(path, staged / path.name, digest)
            delivered[ext] = {"path":str(destination / path.name),"sha256":digest}
        (staged / "runtime.yaml").write_bytes(descriptor.read_bytes())
        evidence = {"status":"qualification-candidate","coordinate":plan["coordinate"],"sourceCommit":args.commit,
                    "sourceTree":args.tree,"inputs":str(output / "plan.json"),"files":delivered,
                    "fixedLibraries":plan["fixedLibraries"],
                    "runtimeDescriptor":{"path":str(destination / "runtime.yaml"),"sha256":plan["descriptorSha256"]},
                    "resolvedClasspath":{"path":str(classpath),"sha256":sealed["classpath"]},
                    "build":{"receipt":str(receipt),"stdout":str(stdout),"exitCode":result["exit_code"]},"productionCompatibility":"unassessed"}
        write_json(staged / "candidate-result.json",evidence)
        require(not destination.exists(), "Candidate coordinate already exists")
        staged.rename(destination)
    print(destination / "candidate-result.json")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True)
    for handler in (prepare, verify_prepared, collect):
        command = commands.add_parser("verify" if handler is verify_prepared else handler.__name__)
        for name in ("owner","task-root","output","commit","tree"):
            command.add_argument("--"+name, required=True)
        command.set_defaults(handler=handler)
    for name in ("version","preflight","preflight-sha256","generator-lock","generator-lock-sha256","provenance","provenance-sha256"):
        commands.choices["prepare"].add_argument("--"+name,required=True)
    commands.choices["collect"].add_argument("--command-receipt",required=True)
    arguments = parser.parse_args()
    try:
        arguments.handler(arguments)
    except (OSError, KeyError, ValueError, TypeError, ElementTree.ParseError,
            subprocess.CalledProcessError, IndexError) as error:
        parser.exit(1, f"Candidate package refused: {error}\n")


if __name__ == "__main__":
    main()
