package org.goldenport.cncf.component.repository

import java.net.{URI, URLClassLoader}
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.{AtomicMoveNotSupportedException, Files, NoSuchFileException, Path, Paths, StandardCopyOption}
import java.lang.reflect.Modifier
import java.util.ServiceLoader
import java.util.jar.JarFile
import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal
import scala.util.Using
import org.goldenport.{Conclusion, Consequence}
import org.goldenport.observation.Descriptor
import org.goldenport.protocol.Protocol
import org.goldenport.observation.{Observation, ObservationRender, Taxonomy}
import org.goldenport.cncf.bootstrap.BootstrapLog
import org.goldenport.cncf.observability.global.{GlobalObservable, ObservabilityScopeDefaults, PersistentBootstrapLog}
import org.goldenport.cncf.component.*
import org.goldenport.cncf.component.cache.{ArchiveKind, ManagedArchiveCache, ManagedCachePolicy}
import org.goldenport.cncf.component.identity.{ComponentIdentityProjection, ComponentReleaseCoordinate}
import org.goldenport.cncf.naming.NamingConventions
import org.goldenport.cncf.backend.collaborator.{CollaboratorClassLoader, CollaboratorFactory}
import org.goldenport.cncf.subsystem.{GenericSubsystemDescriptor, Subsystem}
import org.goldenport.configuration.{Configuration, ConfigurationTrace, ResolvedConfiguration}

/*
 * @since   Jan. 12, 2026
 *  version Jan. 29, 2026
 *  version Feb.  5, 2026
 *  version Mar. 22, 2026
 *  version Apr. 25, 2026
 *  version May. 25, 2026
 *  version Aug. 27, 2026
 * @version Oct. 22, 2026
 * @author  ASAMI, Tomoharu
 */
sealed abstract class ComponentRepository {
  private var _assembly_api_class_loader: Option[ClassLoader] = None

  def discover(): Seq[Component]

  private[repository] def prepareAssemblyApi(): Consequence[AssemblyApiMetadata] =
    Consequence.success(AssemblyApiMetadata())

  private[repository] def installAssemblyApiClassLoader(loader: ClassLoader): Unit =
    _assembly_api_class_loader = Some(loader)

  protected final def with_assembly_api_class_loader(params: ComponentCreate): ComponentCreate =
    _assembly_api_class_loader.map(params.withAssemblyApiClassLoader).getOrElse(params)
}

object ComponentRepository extends GlobalObservable {
  private val _scala_cli_type = "scala-cli"
  private val _component_dir_type = "component-dir"
  private val _component_file_type = "component-file"
  private val _component_dev_dir_type = "component-dev-dir"
  private val _invalid_component_dev_dir_type = "invalid-component-dev-dir"
  private val _subsystem_dev_dir_type = "subsystem-dev-dir"
  private val _standard_repository_type = "standard-repository"
  private val _scala_cli_default_dir = ".scala-build"
  private val _component_dir_default_dir = "component.dir"
  private val _standard_component_repository_url = "https://www.simplemodeling.org/repository/car"
  private val _standard_subsystem_repository_url = "https://www.simplemodeling.org/repository/sar"
  private val _standard_component_repository_path = Paths.get("car")
  private val _standard_subsystem_repository_path = Paths.get("sar")
  private val _remote_connect_timeout_ms = 2000
  private val _remote_read_timeout_ms = 5000

  /** One synchronous archive read owns one shared coordinate/generation pin.
    * Legacy calls discover only an initialized ancestor of this selected path.
    */
  private[cncf] def withArchiveSourceReadC[A](
    archive: Path,
    cacheRoot: Option[Path] = None
  )(use: Path => Consequence[A]): Consequence[A] = Consequence.run {
    def _identity_(path: Path): Path =
      try path.toRealPath()
      catch { case _: NoSuchFileException => path.toAbsolutePath.normalize }
    val original = _identity_(archive)
    def _belongs_(root: Path): Boolean =
      !Files.isDirectory(original) && ArchiveKind.values.exists { kind =>
        (original.startsWith(root.resolve(kind.directory)) && original.getFileName.toString.endsWith(kind.suffix)) || {
          val sources = root.resolve("sources").resolve(kind.directory)
          original.startsWith(sources) && sources.relativize(original).getNameCount == 2 &&
            original.getFileName.toString == "archive" + kind.suffix
        }
      }
    val selected = cacheRoot match {
      case Some(root) => Some(_identity_(root)).filter(_belongs_)
      case None =>
        val defaultroot = _identity_(defaultStandardRepositoryDir())
        Option.when(_belongs_(defaultroot))(defaultroot).orElse {
          Iterator.iterate(original.getParent)(_.getParent).takeWhile(_ != null)
            .find(root => Files.isDirectory(root.resolve("locks/generations")) && _belongs_(root))
        }
    }
    selected match {
      case Some(root) =>
        Using.resource(new ManagedArchiveCache(ManagedCachePolicy.atRoot(root)))(_.withSourceReadC(archive)(use))
      case None => use(archive)
    }
  }

  def discoverAssembly(
    repositories: Vector[ComponentRepository],
    runtimeParent: ClassLoader = getClass.getClassLoader
  ): Vector[Component] =
    ComponentRepositoryAssemblyDiscovery.required(discoverAssemblyC(repositories, runtimeParent))

  def discoverAssemblyC(
    repositories: Vector[ComponentRepository],
    runtimeParent: ClassLoader = getClass.getClassLoader
  ): Consequence[Vector[Component]] =
    discoverAssemblyPartitionsC(repositories, Vector(repositories), runtimeParent).map(_.headOption.getOrElse(Vector.empty))

  def discoverAssembly(
    assemblyRepositories: Vector[ComponentRepository],
    discoveryRepositories: Vector[ComponentRepository]
  ): Vector[Component] =
    ComponentRepositoryAssemblyDiscovery.required(discoverAssemblyC(assemblyRepositories, discoveryRepositories))

  def discoverAssemblyC(
    assemblyRepositories: Vector[ComponentRepository],
    discoveryRepositories: Vector[ComponentRepository]
  ): Consequence[Vector[Component]] =
    discoverAssemblyPartitionsC(assemblyRepositories, Vector(discoveryRepositories))
      .map(_.headOption.getOrElse(Vector.empty))

  private[cncf] def discoverAssemblyPartitionsC(
    assemblyRepositories: Vector[ComponentRepository],
    discoveryPartitions: Vector[Vector[ComponentRepository]],
    runtimeParent: ClassLoader = getClass.getClassLoader
  ): Consequence[Vector[Vector[Component]]] =
    ComponentRepositoryAssemblyDiscovery.discoverC(
      assemblyRepositories,
      discoveryPartitions,
      runtimeParent
    )

  sealed abstract class Specification {
    def build(params: ComponentCreate): ComponentRepository

    /**
     * Enumerates descriptor metadata without resolving an alias or activating
     * a component.  Repository-specific static candidate adapters use this
     * package-internal view to establish canonical identity authority before
     * assembly admission.
     */
    private[cncf] def resolveStaticComponentDescriptors: Vector[ComponentDescriptor] =
      Vector.empty

    def resolveSubsystemDescriptor(
      subsystemName: String
    ): Option[GenericSubsystemDescriptor] = None
    def resolveComponentDescriptor(
      componentName: String
    ): Option[ComponentDescriptor] = None
    /**
     * Resolves only descriptor metadata suitable for pre-activation admission.
     * Implementations must not create a component, class loader, or runtime.
     */
    def resolveStaticComponentDescriptor(
      componentName: String
    ): Option[ComponentDescriptor] =
      resolveComponentDescriptor(componentName)
    /**
     * Resolves component-owned assembly defaults without activating a component
     * or creating a class loader. A repository without the requested CAR is a
     * successful absence; a selected CAR that cannot be loaded is a failure.
     */
    def resolveComponentSubsystemDefaultsC(
      componentName: String
    ): Consequence[Option[GenericSubsystemDescriptor]] =
      resolveComponentSubsystemDefaultsC(componentName, None)
    def resolveComponentSubsystemDefaultsC(
      componentName: String,
      version: Option[String]
    ): Consequence[Option[GenericSubsystemDescriptor]] =
      resolveComponentArchivePath(componentName, version) match {
        case Some(path) =>
          withArchiveSourceReadC(path)(GenericSubsystemDescriptor.loadComponentArchive).map(Some(_))
        case None =>
          Consequence.success(None)
      }
    def resolveComponentArchivePath(
      componentName: String
    ): Option[Path] = None
    def resolveComponentArchivePath(
      componentName: String,
      version: Option[String]
    ): Option[Path] =
      resolveComponentArchivePath(componentName)
  }

  def parseSpecs(
    input: String,
    baseDir: Path
  ): Either[String, Vector[Specification]] = {
    val trimmed = input.trim
    if (trimmed.isEmpty) {
      Right(Vector.empty)
    } else {
      val parts = trimmed.split(",").toVector.map(_.trim).filter(_.nonEmpty)
      val parsed = parts.map(p => _parse_spec(p, baseDir))
      val errors = parsed.collect { case Left(err) => err }
      if (errors.nonEmpty) {
        Left(errors.mkString("; "))
      } else {
        Right(parsed.collect { case Right(s) => s })
      }
    }
  }

  def resolvePackagePrefixes(): Vector[String] = {
    // TEMPORARY:
    // CNCF_DISCOVER_PREFIX is a transitional tuning knob.
    // It will be integrated into the unified Config mechanism
    // and removed from direct env access in a future revision.
    sys.env.get("CNCF_DISCOVER_PREFIX") match {
      case Some(value) =>
        value
          .split(",")
          .map(_.trim)
          .filter(_.nonEmpty)
          .toVector
      case None =>
        Vector.empty
    }
  }

  def defaultStandardRepositoryDir(): Path =
    Paths.get(sys.props.getOrElse("user.home", "."), ".cncf", "cache").normalize

  def defaultLocalRepositoryDir(): Path =
    Paths.get(sys.props.getOrElse("user.home", "."), ".cncf", "local").normalize

  def defaultLocalComponentRepositoryDir(): Path =
    defaultLocalRepositoryDir().resolve("repository").resolve("car")

  def defaultLocalSubsystemRepositoryDir(): Path =
    defaultLocalRepositoryDir().resolve("repository").resolve("sar")

  def standardComponentRepositoryUrl(): String =
    _standard_component_repository_url

  def standardSubsystemRepositoryUrl(): String =
    _standard_subsystem_repository_url

  def standardComponentRepositorySpec(): ComponentRepository.StandardRepository.Specification =
    StandardRepository.Specification(
      StandardRepositoryKind.Car,
      _standard_component_repository_url,
      defaultStandardRepositoryDir()
    )

  def standardSubsystemRepositorySpec(): ComponentRepository.StandardRepository.Specification =
    StandardRepository.Specification(
      StandardRepositoryKind.Sar,
      _standard_subsystem_repository_url,
      defaultStandardRepositoryDir()
    )

  private def _parse_spec(
    spec: String,
    basedir: Path
  ): Either[String, Specification] =
    _parse_standard_url_spec(spec).getOrElse {
    val (kind, diropt) = _split_spec(spec)
    kind match {
      case `_scala_cli_type` =>
        val dir = _resolve_dir(diropt, _scala_cli_default_dir, basedir)
        Right(ScalaCliRepository.Specification(dir))
      case `_component_dir_type` =>
        val dir = _resolve_dir(diropt, _component_dir_default_dir, basedir)
        Right(ComponentDirRepository.Specification(dir))
      case `_component_file_type` =>
        diropt match {
          case Some(_) =>
            val file = _resolve_dir(diropt, "", basedir)
            Right(ComponentFileRepository.Specification(file))
          case None =>
            Left("component-file repository requires a CAR path")
        }
      case `_component_dev_dir_type` =>
        val dir = _resolve_dir(diropt, ".", basedir)
        ComponentDevDirRepository.validate(dir) match {
          case Consequence.Success(_) =>
            Right(ComponentDevDirRepository.Specification(dir))
          case Consequence.Failure(conclusion) =>
            Left(conclusion.display)
        }
      case `_invalid_component_dev_dir_type` =>
        Left("component development directory configuration must be a plain path or component-dev-dir:path; use component-dir/component-file settings for packaged CARs")
      case `_subsystem_dev_dir_type` =>
        val dir = _resolve_dir(diropt, ".", basedir)
        Right(SubsystemDevDirRepository.Specification(dir))
      case `_standard_repository_type` =>
        diropt match {
          case Some(value) =>
            _parse_standard_url_spec(value).map(_.left.map(_.replace("unsupported standard component repository URL", "unsupported standard repository URL")))
              .getOrElse(Left(s"standard-repository requires a URL"))
          case None =>
            Left("standard-repository requires a URL")
        }
      case other =>
        Left(s"unknown component repository type: ${other}")
    }
  }

  private def _parse_standard_url_spec(
    spec: String
  ): Option[Either[String, Specification]] = {
    val trimmed = spec.trim
    if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
      None
    } else {
      val normalized = _strip_trailing_slash(trimmed)
      if (normalized == _standard_component_repository_url)
        Some(Right(standardComponentRepositorySpec()))
      else if (normalized == _standard_subsystem_repository_url)
        Some(Right(standardSubsystemRepositorySpec()))
      else
        Some(Left(s"unsupported standard component repository URL: ${trimmed}"))
    }
  }

  private def _strip_trailing_slash(
    value: String
  ): String =
    value.reverse.dropWhile(_ == '/').reverse

  private def _split_spec(
    spec: String
  ): (String, Option[String]) = {
    val idx = spec.indexOf(':')
    if (idx < 0) {
      (spec, None)
    } else {
      val kind = spec.substring(0, idx)
      val dir = spec.substring(idx + 1)
      val normalized = if (dir.isEmpty) None else Some(dir)
      (kind, normalized)
    }
  }

  private def _resolve_dir(
    diropt: Option[String],
    defaultdir: String,
    basedir: Path
  ): Path = {
    val dir = diropt.getOrElse(defaultdir)
    val path = Paths.get(dir)
    if (path.isAbsolute) {
      path
    } else {
      basedir.resolve(path).normalize
    }
  }

  final class ScalaCliRepository(
    baseDir: Path,
    params: ComponentCreate,
    packagePrefixes: Seq[String]
  ) extends ComponentRepository {
    def discover(): Seq[Component] = {
      _requested_components(params)
      val log = PersistentBootstrapLog.forClass(classOf[ScalaCliRepository], ObservabilityScopeDefaults.Bootstrap)
      log.info(s"scala-cli repository baseDir=${baseDir}")
      val classdirs = _resolve_class_dirs()
      log.info(s"classdirs=${classdirs.mkString(",")}")
      if (classdirs.isEmpty) {
        Nil
      } else {
        val loader = _class_loader_from_paths(classdirs, getClass.getClassLoader)
        _discover_by_scan_ordered(loader, params, classdirs, packagePrefixes, log) match {
          case Consequence.Success(comps) => comps
          case Consequence.Failure(conclusion) =>
            log.warn(s"component discovery failed: ${conclusion.show}")
            Nil
        }
      }
    }

    private def _resolve_class_dirs(): Vector[Path] = {
      if (!Files.exists(baseDir)) {
        Vector.empty
      } else {
        val stream = Files.walk(baseDir)
        try {
          stream
            .iterator()
            .asScala
            .filter(p => Files.isDirectory(p))
            .filter(p => p.getFileName.toString == "classes")
            .toVector
        } finally {
          stream.close()
        }
      }
    }
  }
  object ScalaCliRepository {
    final case class Specification(
      baseDir: Path
    ) extends ComponentRepository.Specification {
      def build(params: ComponentCreate): ComponentRepository = {
        new ScalaCliRepository(
          baseDir = baseDir,
          params = params,
          packagePrefixes = ComponentRepository.resolvePackagePrefixes()
        )
      }
    }
  }

  final class ComponentDirRepository(
    baseDir: Path,
    params: ComponentCreate,
    packagePrefixes: Seq[String],
    releaseonly: Boolean = false,
    repositoryIdentity: Option[String] = None
  ) extends ComponentRepository {
    override private[repository] def prepareAssemblyApi(): Consequence[AssemblyApiMetadata] = {
      val hasrequests = _requested_components(params).nonEmpty
      val repository = repositoryIdentity.getOrElse(baseDir.toAbsolutePath.normalize.toUri.toString)
      val requested = _requested_component_artifacts(baseDir, params, releaseonly, params.managedCacheRoot, repositoryIdentity)
      val artifacts = if (hasrequests) requested else _list_artifacts(baseDir)
        .filterNot(artifact => releaseonly && _is_snapshot_artifact(artifact))
        .map(artifact => _with_repository_coordinate(artifact, repository, params.managedCacheRoot))
      _reject_ambiguous_car_coordinates(artifacts)
      _load_assembly_api_artifacts(artifacts, params.managedCacheRoot)
    }

    def discover(): Seq[Component] = {
      val effectiveparams = with_assembly_api_class_loader(params)
      val requestedcomponents = _requested_components(effectiveparams)
      if (!Files.exists(baseDir)) {
        Nil
      } else {
        val log = PersistentBootstrapLog.forClass(classOf[ComponentDirRepository], ObservabilityScopeDefaults.Bootstrap)
        val origin = ComponentOrigin.Repository("component-dir")
        val hasrequests = requestedcomponents.nonEmpty
        val artifacts = _requested_component_artifacts(baseDir, effectiveparams, releaseonly, effectiveparams.managedCacheRoot, repositoryIdentity)
        val selected =
          if (hasrequests)
            artifacts
          else {
            val repository = repositoryIdentity.getOrElse(baseDir.toAbsolutePath.normalize.toUri.toString)
            _list_artifacts(baseDir).filterNot(artifact => releaseonly && _is_snapshot_artifact(artifact))
              .map(artifact => _with_repository_coordinate(artifact, repository, effectiveparams.managedCacheRoot))
          }
        _reject_ambiguous_car_coordinates(selected)
        val components = selected.flatMap(_discover_artifact(_, effectiveparams, origin, log))
        if (components.nonEmpty) {
          components
        } else {
          log.info("component-dir contains no valid demo JAR components")
          Nil
        }
      }
    }
  }
  object ComponentDirRepository {
    final case class Specification(
      baseDir: Path
    ) extends ComponentRepository.Specification {
      def build(params: ComponentCreate): ComponentRepository = {
        new ComponentDirRepository(
          baseDir = baseDir,
          params = params,
          packagePrefixes = ComponentRepository.resolvePackagePrefixes()
        )
      }

      override def resolveSubsystemDescriptor(
        subsystemName: String
      ): Option[GenericSubsystemDescriptor] =
        ComponentRepository.resolveSubsystemDescriptorFromComponentDir(baseDir, subsystemName)

      override def resolveComponentDescriptor(
        componentName: String
      ): Option[ComponentDescriptor] =
        ComponentRepository.resolveComponentDescriptorFromComponentDir(baseDir, componentName)

      override def resolveStaticComponentDescriptor(
        componentName: String
      ): Option[ComponentDescriptor] =
        ComponentRepository.resolveComponentDescriptorFromComponentDir(baseDir, componentName)

      override private[cncf] def resolveStaticComponentDescriptors: Vector[ComponentDescriptor] =
        ComponentRepository.resolveStaticComponentDescriptorsFromComponentDir(baseDir)

      override def resolveComponentSubsystemDefaultsC(
        componentName: String,
        version: Option[String]
      ): Consequence[Option[GenericSubsystemDescriptor]] =
        ComponentRepository.resolveComponentSubsystemDefaultsFromComponentDirC(baseDir, componentName, version)

      override def resolveComponentArchivePath(
        componentName: String
      ): Option[Path] =
        ComponentRepository.resolveComponentArchivePathFromComponentDir(baseDir, componentName)

      override def resolveComponentArchivePath(
        componentName: String,
        version: Option[String]
      ): Option[Path] =
        ComponentRepository.resolveComponentArchivePathFromComponentDir(baseDir, componentName, version)
    }
  }

  final class ComponentFileRepository(
    file: Path,
    params: ComponentCreate,
    packagePrefixes: Seq[String]
  ) extends ComponentRepository {
    override private[repository] def prepareAssemblyApi(): Consequence[AssemblyApiMetadata] = {
      _requested_components(params)
      withArchiveSourceReadC(file, params.managedCacheRoot)(AssemblyApiClassLoader.loadCar)
    }

    def discover(): Seq[Component] = {
      val effectiveparams = with_assembly_api_class_loader(params)
      _requested_components(effectiveparams)
      if (!Files.isRegularFile(file)) {
        Nil
      } else {
        val log = PersistentBootstrapLog.forClass(classOf[ComponentFileRepository], ObservabilityScopeDefaults.Bootstrap)
        val origin = ComponentOrigin.Repository("component-file")
        val artifact = Artifact(file, ArtifactKind.Car)
        _discover_artifact(artifact, effectiveparams, origin, log)
      }
    }
  }

  object ComponentFileRepository {
    final case class Specification(
      file: Path
    ) extends ComponentRepository.Specification {
      def build(params: ComponentCreate): ComponentRepository =
        new ComponentFileRepository(
          file = file,
          params = params,
          packagePrefixes = ComponentRepository.resolvePackagePrefixes()
        )

      override def resolveSubsystemDescriptor(
        subsystemName: String
      ): Option[GenericSubsystemDescriptor] =
        if (Files.isRegularFile(file))
          withArchiveSourceReadC(file)(GenericSubsystemDescriptor.loadComponentArchive).toOption.filter(_matches_subsystem_descriptor(_, subsystemName))
        else
          None

      override def resolveComponentSubsystemDefaultsC(
        componentName: String,
        version: Option[String]
      ): Consequence[Option[GenericSubsystemDescriptor]] =
        if (Files.isRegularFile(file))
          withArchiveSourceReadC(file) { path => ComponentDescriptorLoader.loadArchive(path).flatMap { descriptor =>
            if (_matches_component_descriptor(descriptor, componentName, version))
              GenericSubsystemDescriptor.loadComponentArchive(path).map(Some(_))
            else
              Consequence.success(None)
          } }
        else
          Consequence.success(None)

      override def resolveComponentDescriptor(
        componentName: String
      ): Option[ComponentDescriptor] =
        if (Files.isRegularFile(file))
          withArchiveSourceReadC(file)(ComponentDescriptorLoader.loadArchive).toOption.filter(_matches_component_descriptor(_, componentName))
        else
          None

      override def resolveStaticComponentDescriptor(
        componentName: String
      ): Option[ComponentDescriptor] =
        if (Files.isRegularFile(file))
          withArchiveSourceReadC(file)(ComponentDescriptorLoader.loadArchive).toOption.filter(_matches_component_descriptor(_, componentName))
        else
          None

      override private[cncf] def resolveStaticComponentDescriptors: Vector[ComponentDescriptor] =
        if (Files.isRegularFile(file))
          withArchiveSourceReadC(file)(ComponentDescriptorLoader.loadArchive).toOption.toVector
        else
          Vector.empty

      override def resolveComponentArchivePath(
        componentName: String
      ): Option[Path] =
        resolveComponentDescriptor(componentName).map(_ => file)

      override def resolveComponentArchivePath(
        componentName: String,
        version: Option[String]
      ): Option[Path] =
        if (Files.isRegularFile(file))
          withArchiveSourceReadC(file)(ComponentDescriptorLoader.loadArchive).toOption
            .filter(_matches_component_descriptor(_, componentName, version))
            .map(_ => file)
        else
          None
    }
  }

  final class ComponentDevDirRepository(
    baseDir: Path,
    params: ComponentCreate,
    packagePrefixes: Seq[String]
  ) extends ComponentRepository {
    override private[repository] def prepareAssemblyApi(): Consequence[AssemblyApiMetadata] = {
      _requested_components(params)
      ComponentDevDirRepository.validate(baseDir).flatMap { _ =>
        AssemblyApiClassLoader.loadDirectory(ComponentDevDirRepository.devComponentApiDirectory(baseDir))
      }
    }

    def discover(): Seq[Component] = {
      val log = PersistentBootstrapLog.forClass(classOf[ComponentDevDirRepository], ObservabilityScopeDefaults.Bootstrap)
      ComponentDevDirRepository.validate(baseDir) match {
        case Consequence.Failure(conclusion) =>
          throw new ComponentRepositoryDiscoveryFailure(conclusion)
        case Consequence.Success(_) =>
          ()
      }
      _requested_components(params)
      val classpath = ComponentDevDirRepository.devRuntimeClasspath(baseDir)
      {
        val classdirs = ComponentDevDirRepository.devComponentClassDirectories(baseDir, classpath)
        if (classdirs.isEmpty) {
          throw new IllegalStateException(ComponentDevDirRepository.noClassDirectoryMessage(baseDir))
        } else {
          val assemblyparams = with_assembly_api_class_loader(params)
          val sourcedescriptors = ComponentDevDirRepository.devComponentDescriptors(baseDir)
          val effectiveparams =
            if (sourcedescriptors.nonEmpty)
              assemblyparams.withComponentDescriptors(
                sourcedescriptors.flatMap(_component_descriptors_for_artifact(assemblyparams, _))
              )
            else
              assemblyparams
          val origin = ComponentOrigin.Repository("component-dev-dir")
          val loader = ComponentLocalFirstClassLoader(
            classpath,
            effectiveparams.assemblyApiClassLoader.getOrElse(getClass.getClassLoader)
          )
          ComponentRepositoryLoaderOwnership.discoverDevelopment(loader, params, log, baseDir) {
            val classnames = _discover_class_names(classdirs, packagePrefixes)
            val factorycomponents = _instantiate_factory_components(
              loader = loader,
              classnames = classnames,
              params = effectiveparams,
              origin = origin,
              log = log,
              artifactname = baseDir.getFileName.toString,
              repositorytype = "component-dev-dir"
            )
            val discovered =
              if (factorycomponents.nonEmpty)
                Consequence.success(factorycomponents.toVector)
              else
                _discover_components(
                  loader,
                  effectiveparams,
                  classdirs,
                  packagePrefixes,
                  origin,
                  log,
                  tolerant = true
            )
            discovered.map(_.map(component => component.withArtifactMetadata(_dev_artifact_metadata(baseDir, component))))
          }
        }
      }
    }

    private def _dev_artifact_metadata(
      base: Path,
      component: Component
    ): Component.ArtifactMetadata = {
      val componentname = component.core.name
      val descriptor = ComponentDevDirRepository.devComponentDescriptors(base).find { candidate =>
        candidate.requireCanonicalIdentityC.toOption.exists { case (componentid, _) =>
          componentid == component.core.componentId
        }
      }
      Component.ArtifactMetadata(
        sourceType = "component-dev-dir",
        name = descriptor.flatMap(_.name).orElse(descriptor.flatMap(_.componentName)).getOrElse(componentname),
        version = descriptor.flatMap(_.version).getOrElse("0.1.0"),
        component = descriptor.flatMap(_.componentName).orElse(Some(componentname)),
        componentId = Some(component.core.componentId),
        subsystem = descriptor.flatMap(_.subsystemName),
        archivePath = Some(base.toString),
        effectiveExtensions = descriptor.map(_.extensions).getOrElse(Map.empty),
        effectiveConfig = descriptor.map(_.config).getOrElse(Map.empty)
      )
    }

  }

  object ComponentDevDirRepository {
    private val _assembly_descriptor_names = Vector(
      "assembly-descriptor.yaml",
      "assembly-descriptor.yml",
      "assembly-descriptor.json",
      "assembly-descriptor.conf",
      "assembly-descriptor.hocon",
      "assembly-descriptor.xml"
    )

    final case class Specification(
      baseDir: Path
    ) extends ComponentRepository.Specification {
      def build(params: ComponentCreate): ComponentRepository =
        new ComponentDevDirRepository(
          baseDir = baseDir,
          params = params,
          packagePrefixes = ComponentRepository.resolvePackagePrefixes()
        )

      override def resolveComponentDescriptor(
        componentName: String
      ): Option[ComponentDescriptor] =
        ComponentDevDirRepository.devComponentDescriptors(baseDir)
          .find(_matches_component_descriptor(_, componentName))

      override def resolveStaticComponentDescriptor(
        componentName: String
      ): Option[ComponentDescriptor] =
        ComponentDevDirRepository.devComponentDescriptors(baseDir)
          .find(_matches_component_descriptor(_, componentName))

      override private[cncf] def resolveStaticComponentDescriptors: Vector[ComponentDescriptor] =
        ComponentDevDirRepository.devComponentDescriptors(baseDir)

      override def resolveComponentSubsystemDefaultsC(
        componentName: String,
        version: Option[String]
      ): Consequence[Option[GenericSubsystemDescriptor]] =
        resolveStaticComponentDescriptor(componentName) match {
          case Some(descriptor) if _matches_component_descriptor(descriptor, componentName, version) =>
            GenericSubsystemDescriptor
              .fromComponentDescriptor(baseDir.resolve("src/main/car"), descriptor)
              .map(Some(_))
          case _ =>
            Consequence.success(None)
        }
    }

    def runtimeClasspathFile(base: Path): Path =
      base.resolve("target").resolve("cncf.d").resolve("runtime-classpath.txt")

    def runtimeManifestFile(base: Path): Path =
      base.resolve("target").resolve("cncf.d").resolve("car-runtime-manifest.json")

    def devComponentApiDirectory(base: Path): Path =
      base.resolve("target").resolve("cozy")

    def inferComponentDescriptors(base: Path): Vector[ComponentDescriptor] = {
      val log = PersistentBootstrapLog.forClass(classOf[ComponentDevDirRepository], ObservabilityScopeDefaults.Bootstrap)
      validate(base).toOption match {
        case None =>
          Vector.empty
        case Some(_) =>
          val classpath = devRuntimeClasspath(base)
          val classdirs = devComponentClassDirectories(base, classpath)
          if (classdirs.isEmpty) {
            Vector.empty
          } else {
            val subsystem = Subsystem(
              name = "component-dev-dir",
              configuration = ResolvedConfiguration(Configuration.empty, ConfigurationTrace.empty)
            )
            val params = ComponentCreate(subsystem, ComponentOrigin.Repository("component-dev-dir"))
            val loader = _class_loader_from_paths(classpath, getClass.getClassLoader)
            val origin = ComponentOrigin.Repository("component-dev-dir")
            val packageprefixes = ComponentRepository.resolvePackagePrefixes()
            val classnames = _discover_class_names(classdirs, packageprefixes)
            val factorycomponents = _instantiate_factory_components(
              loader = loader,
              classnames = classnames,
              params = params,
              origin = origin,
              log = log,
              artifactname = base.getFileName.toString,
              repositorytype = "component-dev-dir"
            )
            val components =
              if (factorycomponents.nonEmpty)
                factorycomponents.toVector
              else
                _discover_components(
                  loader,
                  params,
                  classdirs,
                  packageprefixes,
                  origin,
                  log,
                  tolerant = true
                ).toOption.getOrElse(Vector.empty)
            val declaredreleases = devComponentDescriptors(base).flatMap { descriptor =>
              descriptor.requireCanonicalIdentityC.toOption.map { case (componentid, release) =>
                componentid -> release
              }
            }.toMap
            components
              .flatMap { component =>
                val componentid = component.core.componentId
                component.artifactMetadata.map(_.version).orElse(declaredreleases.get(componentid)).map { release =>
                  ComponentDescriptor(
                    name = Some(componentid.name),
                    version = Some(release),
                    componentName = Some(componentid.name),
                    schemaVersion = Some(3),
                    componentId = Some(componentid)
                  )
                }
              }
              .distinctBy(_.componentId)
          }
      }
    }

    def inferComponentNames(base: Path): Vector[String] =
      inferComponentDescriptors(base)
        .flatMap(x => x.componentName.orElse(x.name))
        .distinct

    def devRuntimeClasspath(base: Path): Vector[Path] = {
      val file = runtimeClasspathFile(base)
      if (!Files.isRegularFile(file)) {
        Vector.empty
      } else {
        Files.readAllLines(file, StandardCharsets.UTF_8).asScala.toVector
          .map(_.trim)
          .filter(_.nonEmpty)
          .flatMap(_.split(java.util.regex.Pattern.quote(File.pathSeparator)).toVector)
          .map(_.trim)
          .filter(_.nonEmpty)
          .map(p => Paths.get(p).toAbsolutePath.normalize)
          .distinct
      }
    }

    /*
     * A prepared component runtime classpath contains its own compiled output
     * plus dependency outputs.  The latter are loadable dependencies, not
     * component candidates: scanning them here makes a selected sibling
     * component appear again through another sibling's classpath.
     */
    def devComponentClassDirectories(
      base: Path,
      classpath: Vector[Path]
    ): Vector[Path] = {
      val target = base.toAbsolutePath.normalize.resolve("target")
      classpath.filter(path =>
        Files.isDirectory(path) && path.startsWith(target)
      )
    }

    def validate(base: Path): Consequence[Unit] = {
      if (!Files.isDirectory(base))
        Consequence.resourceNotFound(
          DevelopmentCarRuntimeAdmission.recoveryMessage(base, s"component development directory not found: ${base}")
        )
      else
        _validate_runtime_classpath_file(base).flatMap { _ =>
          DevelopmentCarRuntimeAdmission.validate(base)
        }
    }

    private def _validate_runtime_classpath_file(base: Path): Consequence[Unit] = {
      val file = runtimeClasspathFile(base)
      try {
        if (!Files.isRegularFile(file) || Files.size(file) == 0L)
          Consequence.resourceInvalid(
            DevelopmentCarRuntimeAdmission.recoveryMessage(base, s"runtime classpath file is missing or empty: $file")
          )
        else
          Consequence.success(())
      } catch {
        case NonFatal(e) =>
          Consequence.resourceInvalid(
            DevelopmentCarRuntimeAdmission.recoveryMessage(
              base,
              s"runtime classpath file cannot be inspected: $file: ${Option(e.getMessage).getOrElse(e.getClass.getName)}"
            )
          )
      }
    }

    def missingRuntimeClasspathMessage(base: Path): String = {
      DevelopmentCarRuntimeAdmission.recoveryMessage(
        base,
        s"runtime classpath file is missing or empty: ${runtimeClasspathFile(base)}"
      )
    }

    def noClassDirectoryMessage(base: Path): String =
      DevelopmentCarRuntimeAdmission.recoveryMessage(
        base,
        s"runtime classpath contains no class directories: ${runtimeClasspathFile(base)}"
      )

    def devComponentDescriptors(base: Path): Vector[ComponentDescriptor] =
      validate(base) match {
        case Consequence.Failure(conclusion) =>
          throw new ComponentRepositoryDiscoveryFailure(conclusion)
        case Consequence.Success(_) =>
          ComponentDescriptorLoader.load(
            base.resolve(DevelopmentCarRuntimeAdmission.COMPONENT_DESCRIPTOR_IDENTITY)
          ) match {
            case Consequence.Success(xs) => xs
            case Consequence.Failure(conclusion) =>
              throw new ComponentRepositoryDiscoveryFailure(conclusion)
          }
      }

  }

  final class SubsystemDevDirRepository(
    baseDir: Path,
    params: ComponentCreate,
    packagePrefixes: Seq[String]
  ) extends ComponentRepository {
    override private[repository] def prepareAssemblyApi(): Consequence[AssemblyApiMetadata] = ComponentRepositoryAssemblyDiscovery.prepareMetadataC(_component_specs(baseDir).map(_.build(params)))

    def discover(): Seq[Component] = {
      val requested = _requested_component_names(params)
      val specs = _component_specs(baseDir)
      if (specs.isEmpty) {
        val log = PersistentBootstrapLog.forClass(classOf[SubsystemDevDirRepository], ObservabilityScopeDefaults.Bootstrap)
        log.warn(s"[subsystem-dev-dir] component development source not found under ${baseDir}")
        Vector.empty
      } else {
        val discovered = specs.flatMap(_.build(with_assembly_api_class_loader(params)).discover()).distinctBy(_.name)
        if (requested.isEmpty)
          discovered
        else
          discovered.filter(component => requested.contains(component.core.componentId.name))
      }
    }

    private def _requested_component_names(params: ComponentCreate): Set[String] =
      params.componentDescriptors.map { descriptor =>
        ComponentRepositoryAssemblyDiscovery.required(descriptor.requireCanonicalIdentityC)._1.name
      }
        .toSet

    private def _component_specs(base: Path): Vector[ComponentRepository.Specification] = {
      val componentdir = base.resolve("component").normalize
      if (!Files.isDirectory(componentdir)) {
        Vector.empty
      } else if (
        Files.isRegularFile(componentdir.resolve("target").resolve("cncf.d").resolve("runtime-classpath.txt")) ||
          Files.isRegularFile(componentdir.resolve("target").resolve("cncf.d").resolve("car-runtime-manifest.json"))
      ) {
        Vector(ComponentDevDirRepository.Specification(componentdir))
      } else {
        Vector(ComponentDirRepository.Specification(componentdir))
      }
    }
  }

  object SubsystemDevDirRepository {
    final case class Specification(
      baseDir: Path
    ) extends ComponentRepository.Specification {
      def build(params: ComponentCreate): ComponentRepository =
        new SubsystemDevDirRepository(
          baseDir = baseDir,
          params = params,
          packagePrefixes = ComponentRepository.resolvePackagePrefixes()
        )

      override def resolveSubsystemDescriptor(
        subsystemName: String
      ): Option[GenericSubsystemDescriptor] =
        GenericSubsystemDescriptor.load(baseDir).toOption
          .filter(_matches_subsystem_descriptor(_, subsystemName))

      override def resolveComponentDescriptor(
        componentName: String
      ): Option[ComponentDescriptor] =
        ComponentRepository.resolveComponentDescriptorFromComponentDir(baseDir.resolve("component").normalize, componentName)

      override def resolveComponentArchivePath(
        componentName: String
      ): Option[Path] =
        ComponentRepository.resolveComponentArchivePathFromComponentDir(baseDir.resolve("component").normalize, componentName)

      override def resolveComponentArchivePath(
        componentName: String,
        version: Option[String]
      ): Option[Path] =
        ComponentRepository.resolveComponentArchivePathFromComponentDir(baseDir.resolve("component").normalize, componentName, version)
    }
  }

  enum StandardRepositoryKind {
    case Car
    case Sar
  }

  final class StandardRepository(
    kind: StandardRepositoryKind,
    baseUrl: String,
    cacheRoot: Path,
    params: ComponentCreate,
    packagePrefixes: Seq[String]
  ) extends ComponentRepository {
    override private[repository] def prepareAssemblyApi(): Consequence[AssemblyApiMetadata] = {
      _ensure_requested_component_artifacts()
      _load_assembly_api_artifacts(
        _requested_component_artifacts(cacheRoot, params, releaseonly = true, cacheroot = Some(cacheRoot)), Some(cacheRoot))
    }

    def discover(): Seq[Component] = {
      _ensure_requested_component_artifacts()
      val repository = new ComponentDirRepository(
        cacheRoot,
        with_assembly_api_class_loader(params).withManagedCacheRoot(cacheRoot),
        packagePrefixes,
        releaseonly = true,
        repositoryIdentity = Some(baseUrl)
      )
      repository.discover()
    }

    private def _ensure_requested_component_artifacts(): Unit =
      kind match {
        case StandardRepositoryKind.Car =>
          _requested_components(params).filterNot { case (name, version) =>
            version.exists(_is_snapshot_version) ||
            _satisfied_by_active_development_component(params, name)
          }.foreach { case (name, version) =>
            val resolved = _resolve_standard_component_artifact(cacheRoot, name, version, releaseonly = true, cacheroot = Some(cacheRoot))
              .orElse {
                Using.resource(ManagedArchiveCache.fromC(params.configuration, Some(cacheRoot)).TAKE)(_ => ())
                _fetch_standard_component_artifact(baseUrl, cacheRoot, name, version)
              }
            if (resolved.isEmpty) {
              val versiontext = version.getOrElse("latest")
              Consequence.resourceNotFound[Unit](
                s"requested component CAR not found: $name",
                Vector(
                  Descriptor.Facet.Component(name),
                  Descriptor.Facet.Artifact(s"$name:$versiontext"),
                  Descriptor.Facet.RepositoryType("standard-car"),
                  Descriptor.Facet.Properties(Map(
                    "repository" -> baseUrl,
                    "cache" -> cacheRoot.toString
                  ))
                )
              ).RAISE
            }
          }
        case StandardRepositoryKind.Sar =>
          ()
      }
  }

  object StandardRepository {
    final case class Specification(
      kind: StandardRepositoryKind,
      baseUrl: String,
      cacheRoot: Path
    ) extends ComponentRepository.Specification {
      def build(params: ComponentCreate): ComponentRepository =
        new StandardRepository(
          kind,
          baseUrl,
          cacheRoot,
          params,
          ComponentRepository.resolvePackagePrefixes()
        )

      override def resolveSubsystemDescriptor(
        subsystemName: String
      ): Option[GenericSubsystemDescriptor] =
        kind match {
          case StandardRepositoryKind.Sar =>
            _resolve_standard_subsystem_descriptor(cacheRoot, subsystemName, releaseonly = true, cacheroot = Some(cacheRoot))
              .orElse(_fetch_standard_subsystem_descriptor(baseUrl, cacheRoot, subsystemName))
          case _ =>
            None
        }

      override def resolveComponentDescriptor(
        componentName: String
      ): Option[ComponentDescriptor] =
        kind match {
          case StandardRepositoryKind.Car =>
            _resolve_standard_component_descriptor(cacheRoot, componentName, releaseonly = true, cacheroot = Some(cacheRoot))
              .orElse(_fetch_standard_component_descriptor(baseUrl, cacheRoot, componentName))
          case _ =>
            None
        }

      override def resolveComponentSubsystemDefaultsC(
        componentName: String,
        version: Option[String]
      ): Consequence[Option[GenericSubsystemDescriptor]] =
        resolveComponentArchivePath(componentName, version) match {
          case Some(path) =>
            withArchiveSourceReadC(path, Some(cacheRoot))(GenericSubsystemDescriptor.loadComponentArchive).map(Some(_))
          case None => Consequence.success(None)
        }

      override def resolveComponentArchivePath(
        componentName: String
      ): Option[Path] =
        resolveComponentArchivePath(componentName, None)

      override def resolveComponentArchivePath(
        componentName: String,
        version: Option[String]
      ): Option[Path] =
        kind match {
          case StandardRepositoryKind.Car =>
            _resolve_standard_component_artifact(cacheRoot, componentName, version, releaseonly = true, cacheroot = Some(cacheRoot))
              .orElse(_fetch_standard_component_artifact(baseUrl, cacheRoot, componentName, version))
              .collect { case Artifact(path, ArtifactKind.Car, _) => path }
          case _ =>
            None
        }
    }
  }

  def resolveSubsystemDescriptor(
    specs: Seq[Specification],
    subsystemName: String
  ): Option[GenericSubsystemDescriptor] =
    specs.iterator.flatMap(_.resolveSubsystemDescriptor(subsystemName)).toSeq.headOption

  def resolveComponentDescriptor(
    specs: Seq[Specification],
    componentName: String
  ): Option[ComponentDescriptor] =
    specs.iterator.flatMap(_.resolveComponentDescriptor(componentName)).toSeq.headOption

  def resolveComponentArchivePath(
    specs: Seq[Specification],
    componentName: String
  ): Option[Path] =
    specs.iterator.flatMap(_.resolveComponentArchivePath(componentName)).toSeq.headOption

  private[cncf] def assemblyPreflightDescriptors(
    specs: Seq[Specification],
    descriptors: Vector[ComponentDescriptor]
  ): Vector[ComponentDescriptor] = {
    val prepareddescriptors = specs.flatMap {
      case ComponentDevDirRepository.Specification(baseDir) =>
        ComponentDevDirRepository.devComponentDescriptors(baseDir)
      case SubsystemDevDirRepository.Specification(baseDir) =>
        ComponentDevDirRepository.devComponentDescriptors(baseDir.resolve("component").normalize)
      case _ =>
        Vector.empty
    }
    prepareddescriptors.foldLeft(descriptors) { (z, descriptor) =>
      descriptor.requireCanonicalIdentityC.toOption match {
        case Some(identity) if z.exists(_.requireCanonicalIdentityC.toOption.contains(identity)) => z
        case Some(_) => z :+ descriptor
        case None => z
      }
    }
  }

  private[cncf] def developmentComponentClaims(
    specs: Seq[Specification]
  ): Map[Specification, Set[(ComponentId, String)]] =
    specs.flatMap { spec =>
      val descriptors = spec match {
        case ComponentDevDirRepository.Specification(baseDir) =>
          ComponentDevDirRepository.devComponentDescriptors(baseDir)
        case SubsystemDevDirRepository.Specification(baseDir) =>
          val componentdir = baseDir.resolve("component").normalize
          ComponentDevDirRepository.devComponentDescriptors(componentdir)
        case _ =>
          Vector.empty
      }
      val claims = descriptors
        .flatMap(_.requireCanonicalIdentityC.toOption)
        .toSet
      if (claims.nonEmpty) Some(spec -> claims) else None
    }.toMap

  private[cncf] def descriptorsForSpecification(
    spec: Specification,
    previousspecs: Seq[Specification],
    descriptors: Vector[ComponentDescriptor],
    developmentclaims: Map[Specification, Set[(ComponentId, String)]] = Map.empty
  ): Vector[ComponentDescriptor] = {
    spec match {
      case StandardRepository.Specification(StandardRepositoryKind.Sar, _, _) =>
        Vector.empty
      case _ =>
        developmentclaims.get(spec) match {
          case Some(claims) =>
            descriptors.filter(_is_descriptor_claimed(_, claims))
          case None =>
            val claimed = developmentclaims.values.flatten.toSet
            val eligible = descriptors.filterNot(_is_descriptor_claimed(_, claimed))
            val unresolved = eligible.filterNot(_is_descriptor_satisfied_by_specs(_, previousspecs))
            spec match {
              case _: ComponentFileRepository.Specification =>
                unresolved.filter(_is_descriptor_satisfied_by_specs(_, Seq(spec)))
              case _ =>
                unresolved
            }
        }
    }
  }

  private[cncf] def unresolvedDescriptorsForSearch(
    previousspecs: Seq[Specification],
    descriptors: Vector[ComponentDescriptor],
    developmentclaims: Map[Specification, Set[(ComponentId, String)]] = Map.empty
  ): Vector[ComponentDescriptor] =
    descriptors
      .filterNot(_is_descriptor_claimed(_, developmentclaims.values.flatten.toSet))
      .filterNot(_is_descriptor_satisfied_by_specs(_, previousspecs))

  private def _is_descriptor_claimed(
    descriptor: ComponentDescriptor,
    claims: Set[(ComponentId, String)]
  ): Boolean =
    descriptor.requireCanonicalIdentityC.toOption.exists(claims.contains)

  private def _is_descriptor_satisfied_by_specs(
    descriptor: ComponentDescriptor,
    specs: Seq[Specification]
  ): Boolean =
    descriptor.requireCanonicalIdentityC.toOption.exists { case (componentid, release) =>
      specs.filterNot(_.isInstanceOf[StandardRepository.Specification]).exists { spec =>
        spec.resolveComponentDescriptor(componentid.name).exists(_matches_component_descriptor(_, componentid.name, Some(release))) ||
          spec.resolveComponentArchivePath(componentid.name, Some(release)).nonEmpty
      }
    }

  def resolveSubsystemDescriptorFromComponentDir(
    baseDir: Path,
    subsystemName: String
  ): Option[GenericSubsystemDescriptor] = {
    if (!Files.isDirectory(baseDir)) {
      None
    } else {
      _list_artifacts(baseDir).iterator.flatMap {
        case Artifact(path, ArtifactKind.Sar, _) =>
          withArchiveSourceReadC(path)(GenericSubsystemDescriptor.load).toOption
        case Artifact(path, ArtifactKind.SarDir, _) =>
          GenericSubsystemDescriptor.load(path).toOption
        case _ =>
          None
      }.find(_matches_subsystem_descriptor(_, subsystemName))
        .orElse(_resolve_standard_subsystem_descriptor(baseDir, subsystemName))
    }
  }

  def resolveComponentDescriptorFromComponentDir(
    baseDir: Path,
    componentName: String
  ): Option[ComponentDescriptor] = {
    if (!Files.isDirectory(baseDir)) {
      None
    } else {
      _list_artifacts(baseDir).iterator.flatMap {
        case Artifact(path, ArtifactKind.Car, _) =>
          withArchiveSourceReadC(path)(ComponentDescriptorLoader.loadArchive).toOption
        case Artifact(path, ArtifactKind.CarDir, _) =>
          ComponentDescriptorLoader.loadArchive(path).toOption
        case _ =>
          None
      }.find(_matches_component_descriptor(_, componentName))
        .orElse(_resolve_standard_component_descriptor(baseDir, componentName))
    }
  }

  private[cncf] def resolveStaticComponentDescriptorsFromComponentDir(
    baseDir: Path
  ): Vector[ComponentDescriptor] =
    if (!Files.isDirectory(baseDir)) {
      Vector.empty
    } else {
      _list_artifacts(baseDir).iterator.flatMap {
        case Artifact(path, ArtifactKind.Car | ArtifactKind.CarDir, _) =>
          withArchiveSourceReadC(path)(ComponentDescriptorLoader.loadArchive).toOption
        case _ =>
          None
      }.toVector
    }

  def resolveComponentSubsystemDefaultsFromComponentDirC(
    baseDir: Path,
    componentName: String,
    version: Option[String]
  ): Consequence[Option[GenericSubsystemDescriptor]] = {
    if (!Files.isDirectory(baseDir))
      Consequence.success(None)
    else {
      val artifacts = _resolve_requested_component_artifact(baseDir, componentName, version)
        .filter(artifact => artifact.kind == ArtifactKind.Car || artifact.kind == ArtifactKind.CarDir)
      val resolved =
        if (artifacts.nonEmpty)
          artifacts.foldLeft(Consequence.success(Option.empty[GenericSubsystemDescriptor])) { (z, artifact) =>
            z.flatMap {
              case some @ Some(_) => Consequence.success(some)
              case None => _component_subsystem_defaults_c(artifact, componentName, version)
            }
          }
        else
          Consequence.success(None)
      resolved.flatMap {
        case some @ Some(_) => Consequence.success(some)
        case None => _unversioned_component_descriptor_result_c(baseDir, componentName, version)
      }
    }
  }

  private def _unversioned_component_descriptor_result_c(
    baseDir: Path,
    componentname: String,
    version: Option[String]
  ): Consequence[Option[GenericSubsystemDescriptor]] =
    _find_unversioned_component_descriptor(baseDir, componentname, version) match {
      case Some(path) =>
        version match {
          case Some(requestedversion) =>
            Consequence.resourceInvalid(
              s"component descriptor has no release for requested version: component=${componentname}, version=${requestedversion}, path=${path}"
            )
          case None =>
            Consequence.success(None)
        }
      case None =>
        Consequence.success(None)
    }

  private def _find_unversioned_component_descriptor(
    baseDir: Path,
    componentname: String,
    version: Option[String]
  ): Option[Path] =
    version.flatMap { _ =>
      val requestedid = ComponentId.parseC(componentname).toOption
      _list_artifacts(baseDir).iterator.collect {
        case Artifact(path, ArtifactKind.Car | ArtifactKind.CarDir, _) => path
      }.find { path =>
        withArchiveSourceReadC(path)(ComponentDescriptorLoader.probeArchiveComponentIdentityC).toOption match {
          case Some((componentid, descriptorversion)) =>
            descriptorversion.isEmpty && requestedid.contains(componentid)
          case _ =>
            false
        }
      }
    }

  private def _component_subsystem_defaults_c(
    artifact: Artifact,
    componentname: String,
    version: Option[String]
  ): Consequence[Option[GenericSubsystemDescriptor]] =
    artifact match {
      case Artifact(path, ArtifactKind.Car, _) =>
        withArchiveSourceReadC(path) { input =>
          ComponentDescriptorLoader.loadArchive(input).flatMap { descriptor =>
            if (_matches_component_descriptor(descriptor, componentname, version))
              GenericSubsystemDescriptor.loadComponentArchive(input).map(Some(_))
            else
              Consequence.success(None)
          }
        }
      case Artifact(path, ArtifactKind.CarDir, _) =>
        ComponentDescriptorLoader.loadArchive(path).flatMap { descriptor =>
          if (_matches_component_descriptor(descriptor, componentname, version))
            GenericSubsystemDescriptor.fromComponentDescriptor(path, descriptor).map(Some(_))
          else
            Consequence.success(None)
        }
      case _ =>
        Consequence.success(None)
    }

  def resolveComponentArchivePathFromComponentDir(
    baseDir: Path,
    componentName: String
  ): Option[Path] =
    resolveComponentArchivePathFromComponentDir(baseDir, componentName, None)

  def resolveComponentArchivePathFromComponentDir(
    baseDir: Path,
    componentName: String,
    version: Option[String]
  ): Option[Path] = {
    if (!Files.isDirectory(baseDir)) {
      None
    } else {
      _list_artifacts(baseDir).iterator.flatMap {
        case Artifact(path, ArtifactKind.Car, _) =>
          withArchiveSourceReadC(path)(ComponentDescriptorLoader.loadArchive).toOption
            .filter(_matches_component_descriptor(_, componentName, version))
            .map(_ => path)
        case _ =>
          None
      }.toSeq.headOption
        .orElse(_resolve_standard_component_artifact(baseDir, componentName, version).collect {
          case Artifact(path, ArtifactKind.Car, _) => path
        })
    }
  }

  private def _matches_subsystem_descriptor(
    descriptor: GenericSubsystemDescriptor,
    subsystemname: String
  ): Boolean = {
    val requested = subsystemname.trim
    val versionedname =
      descriptor.version.map(v => s"${descriptor.subsystemName}-${v}")
    descriptor.subsystemName == requested ||
      versionedname.contains(requested) ||
      descriptor.path.getFileName.toString.stripSuffix(".sar").stripSuffix(".zip") == requested
  }

  private def _matches_component_descriptor(
    descriptor: ComponentDescriptor,
    componentname: String
  ): Boolean =
    (for {
      (componentid, _) <- descriptor.requireCanonicalIdentityC.toOption
      requestedid <- ComponentId.parseC(componentname).toOption
    } yield componentid == requestedid).getOrElse(false)

  private def _matches_component_descriptor(
    descriptor: ComponentDescriptor,
    componentname: String,
    version: Option[String]
  ): Boolean =
    _matches_component_descriptor(descriptor, componentname) &&
      descriptor.requireCanonicalIdentityC.toOption.exists { case (_, release) =>
        version.forall(_ == release)
      }

  private def _component_descriptors_for_artifact(
    params: ComponentCreate,
    descriptor: ComponentDescriptor
  ): Vector[ComponentDescriptor] = {
    val (packagedid, _) = ComponentRepositoryAssemblyDiscovery.required(descriptor.requireCanonicalIdentityC)
    val matched = params.componentDescriptors.filter { requested =>
      val (requestedid, _) = ComponentRepositoryAssemblyDiscovery.required(requested.requireCanonicalIdentityC)
      packagedid == requestedid
    }
    if (matched.nonEmpty)
      matched.map(requested => _merge_packaged_descriptor(descriptor, requested))
    else
      Vector(descriptor)
  }

  private def _merge_packaged_descriptor(
    packaged: ComponentDescriptor,
    requested: ComponentDescriptor
  ): ComponentDescriptor =
    packaged.copy(
      extensionBindings = packaged.extensionBindings ++ requested.extensionBindings
    )

  private def _component_descriptor_names(
    descriptor: ComponentDescriptor
  ): Vector[String] =
    (Vector(descriptor.componentName, descriptor.name).flatten ++ descriptor.componentlets.map(_.name))
      .filter(_.trim.nonEmpty)

  private def _class_loader_from_paths(
    paths: Seq[Path],
    parent: ClassLoader
  ): URLClassLoader = {
    val urls = paths.map(_.toUri.toURL).toArray
    new URLClassLoader(urls, parent)
  }

  private def _discover_service_loader(
    loader: URLClassLoader,
    params: ComponentCreate,
    origin: ComponentOrigin
  ): Vector[Component] = {
    val withorigin = params.withOrigin(origin)
    val components =
      ServiceLoader.load(classOf[Component], loader).iterator.asScala.toVector
    val factories =
      ServiceLoader
        .load(classOf[Component.BundleFactory], loader)
        .iterator
        .asScala
        .toVector
    val fromfactories = factories.flatMap(_.create(withorigin).participants)
    val direct = components.map(_initialize_component(withorigin))
    if (fromfactories.nonEmpty)
      fromfactories ++ direct.filterNot(d => fromfactories.exists(f => NamingConventions.equivalentByNormalized(f.name, d.name)))
    else
      direct
  }

  private def _discover_from_artifacts(
    basedir: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    releaseonly: Boolean = false
  ): Seq[Component] = {
    val artifacts = _list_artifacts(basedir).filterNot(artifact => releaseonly && _is_snapshot_artifact(artifact))
    artifacts.flatMap { artifact =>
      artifact.kind match {
        case ArtifactKind.Jar => _discover_component_from_jar(artifact.path, params, origin, log)
        case ArtifactKind.Car => _discover_component_from_car(artifact.path, params, origin, log)
        case ArtifactKind.CarDir => _discover_component_from_car_dir(artifact.path, params, origin, log)
        case ArtifactKind.Sar => _discover_component_from_sar(artifact.path, params, origin, log)
        case ArtifactKind.SarDir => _discover_component_from_sar_dir(artifact.path, params, origin, log)
      }
    }
  }

  private def _list_artifacts(basedir: Path): Vector[Artifact] = {
    if (!Files.exists(basedir)) {
      Vector.empty
    } else if (_looks_like_sar_dir(basedir)) {
      Vector(Artifact(basedir, ArtifactKind.SarDir))
    } else if (_looks_like_car_dir(basedir)) {
      Vector(Artifact(basedir, ArtifactKind.CarDir))
    } else {
      val stream = Files.list(basedir)
      try {
        stream
          .iterator()
          .asScala
          .flatMap { p =>
            val filename = p.getFileName.toString
            if (Files.isRegularFile(p)) {
              if (filename.endsWith(".car")) {
                Some(Artifact(p, ArtifactKind.Car))
              } else if (filename.endsWith(".sar")) {
                Some(Artifact(p, ArtifactKind.Sar))
              } else if (filename.endsWith(".jar")) {
                Some(Artifact(p, ArtifactKind.Jar))
              } else {
                None
              }
            } else if (Files.isDirectory(p) && _looks_like_sar_dir(p)) {
              Some(Artifact(p, ArtifactKind.SarDir))
            } else if (Files.isDirectory(p) && _looks_like_car_dir(p)) {
              Some(Artifact(p, ArtifactKind.CarDir))
            } else {
              None
            }
          }
          .toVector
          .sortBy(_.path.toString)
      } finally {
        stream.close()
      }
    }
  }

  private def _load_assembly_api_artifacts(
    artifacts: Vector[Artifact],
    cacheroot: Option[Path] = None
  ): Consequence[AssemblyApiMetadata] =
    artifacts.foldLeft(Consequence.success(AssemblyApiMetadata())) { (z, artifact) =>
      for {
        acc <- z
        metadata <- artifact.kind match {
          case ArtifactKind.Car => withArchiveSourceReadC(artifact.path, cacheroot)(AssemblyApiClassLoader.loadCar)
          case ArtifactKind.CarDir => AssemblyApiClassLoader.loadDirectory(artifact.path)
          case ArtifactKind.Sar => withArchiveSourceReadC(artifact.path, cacheroot)(AssemblyApiClassLoader.loadSar)
          case ArtifactKind.SarDir => AssemblyApiClassLoader.loadSarDirectory(artifact.path)
          case _ => Consequence.success(AssemblyApiMetadata())
        }
      } yield acc ++ metadata
    }

  private def _with_repository_coordinate(artifact: Artifact, repository: String, cacheRoot: Option[Path]): Artifact =
    if (artifact.kind != ArtifactKind.Car) artifact
    else {
      val identity = withArchiveSourceReadC(artifact.path, cacheRoot)(ComponentDescriptorLoader.loadArchive).toOption
        .flatMap(_.requireCanonicalIdentityC.toOption)
        .map { case (id, release) => repository -> s"${id.name}:$release" }
      artifact.copy(repositoryCoordinate = identity)
    }

  private def _reject_ambiguous_car_coordinates(artifacts: Vector[Artifact]): Unit = {
    val duplicates = artifacts.filter(_.kind == ArtifactKind.Car)
      .flatMap(artifact => artifact.repositoryCoordinate.map(_ -> artifact.path))
      .groupBy(_._1).toVector.filter(_._2.map(_._2).distinct.size > 1).sortBy(_._1.toString)
    if (duplicates.nonEmpty) {
      val ((repository, coordinate), paths) = duplicates.head
      val detail = paths.map(_._2.toString).sorted.mkString(", ")
      val failure: Consequence[Unit] = Consequence.resourceInvalid(
        s"Ambiguous CAR repository coordinate $coordinate in $repository: $detail; publish one selected archive or use an explicit file")
      ComponentRepositoryAssemblyDiscovery.required(failure)
    }
  }

  private def _requested_component_artifacts(
    basedir: Path,
    params: ComponentCreate,
    releaseonly: Boolean = false,
    cacheroot: Option[Path] = None,
    repositoryIdentity: Option[String] = None
  ): Vector[Artifact] = {
    val repository = repositoryIdentity.getOrElse(basedir.toAbsolutePath.normalize.toUri.toString)
    _requested_components(params).flatMap { case (name, version) =>
      _resolve_requested_component_artifact(basedir, name, version, releaseonly, cacheroot).map { artifact =>
        if (artifact.kind == ArtifactKind.Car && version.nonEmpty)
          artifact.copy(repositoryCoordinate = Some(repository -> s"$name:${version.get}"))
        else artifact
      }
    }.distinct
  }

  private def _requested_components(
    params: ComponentCreate
  ): Vector[(String, Option[String])] =
    params.componentDescriptors.map { descriptor =>
      val (componentid, release) = ComponentRepositoryAssemblyDiscovery.required(descriptor.requireCanonicalIdentityC)
      componentid.name -> Some(release)
    }.distinct

  private def _satisfied_by_active_development_component(
    params: ComponentCreate,
    componentname: String
  ): Boolean =
    ComponentId.parseC(componentname).toOption.exists { componentid =>
      params.subsystem.components.exists { component =>
        component.origin match {
          case ComponentOrigin.Repository("component-dev-dir") =>
            component.core.componentId == componentid
          case _ =>
            false
        }
      }
    }

  private def _resolve_requested_component_artifact(
    basedir: Path,
    componentname: String,
    version: Option[String],
    releaseonly: Boolean = false,
    cacheroot: Option[Path] = None
  ): Vector[Artifact] = {
    val flat = _list_matching_artifacts(basedir, componentname, version, cacheroot)
    val artifacts =
      if (flat.nonEmpty)
        flat
      else
        _resolve_standard_component_artifact(basedir, componentname, version, releaseonly, cacheroot).toVector
    if (releaseonly)
      artifacts.filterNot(_is_snapshot_artifact)
    else
      artifacts
  }

  private def _list_matching_artifacts(
    basedir: Path,
    componentname: String,
    version: Option[String],
    cacheroot: Option[Path] = None
  ): Vector[Artifact] =
    ComponentId.parseC(componentname).toOption.toVector.flatMap { _ =>
      _list_artifacts(basedir).filter { artifact =>
      artifact.kind match {
        case ArtifactKind.Car | ArtifactKind.CarDir =>
          _artifact_matches_component_descriptor(artifact, componentname, version, cacheroot)
        case ArtifactKind.Sar | ArtifactKind.SarDir =>
          _artifact_matches_subsystem_component(artifact, componentname, version, cacheroot)
        case ArtifactKind.Jar => false
      }
    }
    }

  private def _artifact_matches_component_descriptor(
    artifact: Artifact,
    componentname: String,
    version: Option[String],
    cacheroot: Option[Path]
  ): Boolean = {
    val descriptor = artifact.kind match {
      case ArtifactKind.Car =>
        withArchiveSourceReadC(artifact.path, cacheroot)(ComponentDescriptorLoader.loadArchive).toOption
      case ArtifactKind.CarDir =>
        ComponentDescriptorLoader.loadArchive(artifact.path).toOption
      case _ =>
        None
    }
    descriptor.exists(_matches_component_descriptor(_, componentname, version))
  }

  private def _artifact_matches_subsystem_component(
    artifact: Artifact,
    componentname: String,
    version: Option[String],
    cacheroot: Option[Path]
  ): Boolean = {
    val descriptor = artifact.kind match {
      case ArtifactKind.Sar | ArtifactKind.SarDir =>
        withArchiveSourceReadC(artifact.path, cacheroot)(GenericSubsystemDescriptor.load).toOption
      case _ =>
        None
    }
    descriptor.exists { subsystemdescriptor =>
      subsystemdescriptor.componentBindings.exists { binding =>
        ComponentId.parseC(componentname).toOption.exists { componentid =>
          binding.componentId.contains(componentid) &&
            version.forall(v => binding.componentVersion.contains(v))
        }
      }
    }
  }

  private def _resolve_standard_component_descriptor(
    basedir: Path,
    componentname: String,
    releaseonly: Boolean = false,
    cacheroot: Option[Path] = None
  ): Option[ComponentDescriptor] =
    _resolve_standard_component_artifact(basedir, componentname, None, releaseonly, cacheroot).iterator.flatMap {
      case Artifact(path, ArtifactKind.Car, _) =>
        withArchiveSourceReadC(path, cacheroot)(ComponentDescriptorLoader.loadArchive).toOption
      case Artifact(path, ArtifactKind.CarDir, _) =>
        ComponentDescriptorLoader.loadArchive(path).toOption
      case _ =>
        None
    }.toSeq.headOption

  private def _resolve_standard_component_artifact(
    basedir: Path,
    componentname: String,
    version: Option[String],
    releaseonly: Boolean = false,
    cacheroot: Option[Path] = None
  ): Option[Artifact] =
    ComponentId.parseC(componentname).toOption.iterator.flatMap { componentid =>
      _standard_component_repository_roots(basedir).iterator.flatMap { root =>
        _resolve_canonical_component_artifact(root, componentid, version, releaseonly, cacheroot)
      }
    }.toSeq.headOption

  private def _resolve_canonical_component_artifact(
    repositoryroot: Path,
    componentid: ComponentId,
    version: Option[String],
    releaseonly: Boolean,
    cacheroot: Option[Path]
  ): Option[Artifact] = {
    val projection = ComponentIdentityProjection.of(componentid.sharedIdentity)
    val artifactroot = repositoryroot
      .resolve(projection.mavenGroupId().replace('.', '/'))
      .resolve(projection.mavenArtifactId())
    if (!Files.isDirectory(artifactroot)) {
      None
    } else {
      val versions0 = version.map(v => Vector(v)).getOrElse(_version_dirs_desc(artifactroot))
      val versions =
        if (releaseonly) versions0.filterNot(_is_snapshot_version) else versions0
      versions.iterator.flatMap { release =>
        val coordinate = ComponentReleaseCoordinate.create(componentid.sharedIdentity, release)
        if (coordinate.isSuccess()) {
          val artifact = repositoryroot.resolve(coordinate.value().get().carRepositoryRelativePath())
          _canonical_component_artifact(artifact, componentid, release, cacheroot)
        } else {
          None
        }
      }.toSeq.headOption
    }
  }

  private def _resolve_standard_subsystem_descriptor(
    basedir: Path,
    subsystemname: String,
    releaseonly: Boolean = false,
    cacheroot: Option[Path] = None
  ): Option[GenericSubsystemDescriptor] =
    _resolve_standard_subsystem_artifact(basedir, subsystemname, releaseonly).flatMap {
      case Artifact(path, ArtifactKind.Sar, _) => withArchiveSourceReadC(path, cacheroot)(GenericSubsystemDescriptor.load).toOption
      case Artifact(path, ArtifactKind.SarDir, _) => GenericSubsystemDescriptor.load(path).toOption
      case _ => None
    }

  private def _resolve_standard_subsystem_artifact(
    basedir: Path,
    subsystemname: String,
    releaseonly: Boolean = false
  ): Option[Artifact] =
    _standard_subsystem_repository_roots(basedir).iterator.flatMap { root =>
      _resolve_standard_artifact(root, subsystemname, None, ".sar", ArtifactKind.Sar, releaseonly)
    }.toSeq.headOption

  private def _standard_component_repository_roots(
    basedir: Path
  ): Vector[Path] =
    Vector(
      basedir,
      basedir.resolve("repository").resolve(_standard_component_repository_path),
      basedir.resolve(_standard_component_repository_path)
    ).distinct

  private def _standard_subsystem_repository_roots(
    basedir: Path
  ): Vector[Path] =
    Vector(
      basedir,
      basedir.resolve("repository").resolve(_standard_subsystem_repository_path),
      basedir.resolve(_standard_subsystem_repository_path)
    ).distinct

  private def _resolve_standard_artifact(
    repositoryroot: Path,
    name: String,
    version: Option[String],
    suffix: String,
    kind: ArtifactKind,
    releaseonly: Boolean = false
  ): Option[Artifact] = {
    val artifactroot = repositoryroot.resolve(name)
    if (!Files.isDirectory(artifactroot)) {
      None
    } else {
      val versions0 =
        version.map(v => Vector(v)).getOrElse(_version_dirs_desc(artifactroot))
      val versions =
        if (releaseonly) versions0.filterNot(_is_snapshot_version) else versions0
      versions.iterator.flatMap { v =>
        val artifact = artifactroot.resolve(v).resolve(s"${name}-${v}${suffix}")
        if (Files.isRegularFile(artifact)) Some(Artifact(artifact, kind)) else None
      }.toSeq.headOption
    }
  }

  private def _fetch_standard_component_descriptor(
    baseurl: String,
    cacheroot: Path,
    componentname: String
  ): Option[ComponentDescriptor] =
    _fetch_standard_component_artifact(baseurl, cacheroot, componentname, None).iterator.flatMap {
      case Artifact(path, ArtifactKind.Car, _) =>
        withArchiveSourceReadC(path, Some(cacheroot))(ComponentDescriptorLoader.loadArchive).toOption
      case _ =>
        None
    }.toSeq.headOption

  private def _fetch_standard_component_artifact(
    baseurl: String,
    cacheroot: Path,
    componentname: String,
    version: Option[String]
  ): Option[Artifact] =
    ComponentId.parseC(componentname).toOption.iterator.flatMap { componentid =>
      _canonical_standard_versions(
        baseurl,
        cacheroot.resolve(_standard_component_repository_path),
        componentid,
        version
      ).iterator.flatMap { release =>
        _fetch_canonical_component_artifact(
          baseurl,
          cacheroot.resolve(_standard_component_repository_path),
          componentid,
          release
        )
      }
    }.toSeq.headOption

  private def _fetch_standard_subsystem_descriptor(
    baseurl: String,
    cacheroot: Path,
    subsystemname: String
  ): Option[GenericSubsystemDescriptor] =
    _fetch_standard_subsystem_artifact(baseurl, cacheroot, subsystemname, None).flatMap {
      case Artifact(path, ArtifactKind.Sar, _) =>
        withArchiveSourceReadC(path, Some(cacheroot))(GenericSubsystemDescriptor.load).toOption
      case _ =>
        None
    }

  private def _fetch_standard_subsystem_artifact(
    baseurl: String,
    cacheroot: Path,
    subsystemname: String,
    version: Option[String]
  ): Option[Artifact] =
    _standard_versions(baseurl, cacheroot.resolve(_standard_subsystem_repository_path), subsystemname, version).iterator.flatMap { v =>
      _fetch_standard_artifact(
        baseurl,
        cacheroot.resolve(_standard_subsystem_repository_path),
        subsystemname,
        v,
        ".sar",
        ArtifactKind.Sar
      )
    }.toSeq.headOption

  private def _standard_versions(
    baseurl: String,
    repositoryroot: Path,
    name: String,
    version: Option[String]
  ): Vector[String] =
    version match {
      case Some(v) if _is_snapshot_version(v) => Vector.empty
      case Some(v) => Vector(v)
      case None =>
      val local = {
        val artifactroot = repositoryroot.resolve(name)
        if (Files.isDirectory(artifactroot)) _version_dirs_desc(artifactroot).filterNot(_is_snapshot_version) else Vector.empty
      }
      if (local.nonEmpty) local else _fetch_standard_metadata_versions(baseurl, name)
    }

  private def _canonical_standard_versions(
    baseurl: String,
    repositoryroot: Path,
    componentid: ComponentId,
    version: Option[String]
  ): Vector[String] =
    version match {
      case Some(v) if _is_snapshot_version(v) => Vector.empty
      case Some(v) => Vector(v)
      case None =>
        val projection = ComponentIdentityProjection.of(componentid.sharedIdentity)
        val artifactroot = repositoryroot
          .resolve(projection.mavenGroupId().replace('.', '/'))
          .resolve(projection.mavenArtifactId())
        val local =
          if (Files.isDirectory(artifactroot)) _version_dirs_desc(artifactroot).filterNot(_is_snapshot_version)
          else Vector.empty
        if (local.nonEmpty) local else _fetch_canonical_metadata_versions(baseurl, componentid)
    }

  private def _fetch_standard_metadata_versions(
    baseurl: String,
    name: String
  ): Vector[String] =
    _read_remote_text(_join_url(baseurl, name, "maven-metadata.xml")).map { text =>
      val latest = _first_xml_tag(text, "latest").orElse(_first_xml_tag(text, "release")).toVector
      val versions = "<version>([^<]+)</version>".r.findAllMatchIn(text).map(_.group(1).trim).filter(_.nonEmpty).toVector
      (latest ++ versions.reverse).distinct.filterNot(_is_snapshot_version)
    }.getOrElse(Vector.empty)

  private def _fetch_canonical_metadata_versions(
    baseurl: String,
    componentid: ComponentId
  ): Vector[String] = {
    val projection = ComponentIdentityProjection.of(componentid.sharedIdentity)
    _read_remote_text(
      _join_url(
        baseurl,
        projection.mavenGroupId().replace('.', '/'),
        projection.mavenArtifactId(),
        "maven-metadata.xml"
      )
    ).map { text =>
      val latest = _first_xml_tag(text, "latest").orElse(_first_xml_tag(text, "release")).toVector
      val versions = "<version>([^<]+)</version>".r.findAllMatchIn(text).map(_.group(1).trim).filter(_.nonEmpty).toVector
      (latest ++ versions.reverse).distinct.filterNot(_is_snapshot_version)
    }.getOrElse(Vector.empty)
  }

  private def _is_snapshot_version(
    version: String
  ): Boolean =
    version.toUpperCase(java.util.Locale.ROOT).endsWith("-SNAPSHOT")

  private def _is_snapshot_artifact(
    artifact: Artifact
  ): Boolean =
    artifact.path.getFileName.toString.toUpperCase(java.util.Locale.ROOT).contains("-SNAPSHOT")

  private def _fetch_standard_artifact(
    baseurl: String,
    repositoryroot: Path,
    name: String,
    version: String,
    suffix: String,
    kind: ArtifactKind
  ): Option[Artifact] = {
    val filename = s"${name}-${version}${suffix}"
    val target = repositoryroot.resolve(name).resolve(version).resolve(filename)
    if (Files.isRegularFile(target)) {
      Some(Artifact(target, kind))
    } else {
      try {
        val url = _join_url(baseurl, name, version, filename)
        _managed_download(url, repositoryroot.getParent, target,
          org.goldenport.cncf.component.cache.ArchiveKind.Sar)
        Some(Artifact(target, kind))
      } catch {
        case error: org.goldenport.cncf.component.cache.CacheFailure if _missing_remote_artifact(error) => None
        case error: org.goldenport.cncf.component.cache.CacheFailure => throw error
        case NonFatal(_) => None
      }
    }
  }

  private def _fetch_canonical_component_artifact(
    baseurl: String,
    repositoryroot: Path,
    componentid: ComponentId,
    release: String
  ): Option[Artifact] = {
    val coordinate = ComponentReleaseCoordinate.create(componentid.sharedIdentity, release)
    if (!coordinate.isSuccess()) {
      None
    } else {
      val relative = coordinate.value().get().carRepositoryRelativePath()
      val target = repositoryroot.resolve(relative)
      _canonical_component_artifact(target, componentid, release, Some(repositoryroot.getParent)).orElse {
        try {
          val parts = relative.toString.replace(File.separatorChar, '/').split('/').toSeq
          _managed_download(_join_url(baseurl, parts*), repositoryroot.getParent, target,
            org.goldenport.cncf.component.cache.ArchiveKind.Car)
          _canonical_component_artifact(target, componentid, release, Some(repositoryroot.getParent))
        } catch {
          case error: org.goldenport.cncf.component.cache.CacheFailure if _missing_remote_artifact(error) => None
          case error: org.goldenport.cncf.component.cache.CacheFailure => throw error
          case NonFatal(_) => None
        }
      }
    }
  }

  private def _canonical_component_artifact(
    path: Path,
    componentid: ComponentId,
    release: String,
    cacheroot: Option[Path]
  ): Option[Artifact] =
    if (Files.isRegularFile(path))
      withArchiveSourceReadC(path, cacheroot)(ComponentDescriptorLoader.loadArchive).toOption
        .filter(_.requireCanonicalIdentityC.toOption.contains(componentid -> release))
        .map(_ => Artifact(path, ArtifactKind.Car))
    else
      None

  private def _read_remote_text(
    url: String
  ): Option[String] =
    try {
      val uri = URI.create(url)
      val connection = uri.toURL.openConnection()
      connection.setConnectTimeout(_remote_connect_timeout_ms)
      connection.setReadTimeout(_remote_read_timeout_ms)
      Using.resource(connection.getInputStream) { in =>
        new String(in.readAllBytes(), StandardCharsets.UTF_8)
      } match {
        case text if text.trim.nonEmpty => Some(text)
        case _ => None
      }
    } catch {
      case NonFatal(_) => None
    }

  private def _missing_remote_artifact(error: org.goldenport.cncf.component.cache.CacheFailure): Boolean =
    error.reason == org.goldenport.cncf.component.cache.CacheFailure.Reason.IoFailure &&
      error.operation == "download" && error.getCause.isInstanceOf[java.io.FileNotFoundException] &&
      error.getSuppressed.isEmpty && error.getCause.getSuppressed.isEmpty

  private def _managed_download(
    url: String,
    cacheroot: Path,
    target: Path,
    kind: org.goldenport.cncf.component.cache.ArchiveKind
  ): Unit = {
    val cache = new org.goldenport.cncf.component.cache.ManagedArchiveCache(
      org.goldenport.cncf.component.cache.ManagedCachePolicy.atRoot(cacheroot))
    try cache.publishSource(target, kind) { prepared =>
      val connection = URI.create(url).toURL.openConnection()
      connection.setConnectTimeout(_remote_connect_timeout_ms)
      connection.setReadTimeout(_remote_read_timeout_ms)
      Using.resource(connection.getInputStream) { input =>
        Using.resource(Files.newOutputStream(prepared)) { output =>
          val buffer = new Array[Byte](65536)
          var count = input.read(buffer)
          while (count >= 0) {
            if (count > 0) {
              output.write(buffer, 0, count)
            }
            count = input.read(buffer)
          }
        }
      }
    } finally cache.close()
  }

  private def _first_xml_tag(
    text: String,
    tag: String
  ): Option[String] = {
    val pattern = s"<${tag}>([^<]+)</${tag}>".r
    pattern.findFirstMatchIn(text).map(_.group(1).trim).filter(_.nonEmpty)
  }

  private def _join_url(
    base: String,
    parts: String*
  ): String =
    (_strip_trailing_slash(base) +: parts.map(_.stripPrefix("/").stripSuffix("/"))).mkString("/")

  private def _version_dirs_desc(root: Path): Vector[String] = {
    val stream = Files.list(root)
    try {
      stream.iterator.asScala
        .filter(Files.isDirectory(_))
        .map(_.getFileName.toString)
        .toVector
        .sorted(Ordering[String].reverse)
    } finally {
      stream.close()
    }
  }

  private def _discover_artifact(
    artifact: Artifact,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog
  ): Seq[Component] =
    artifact.kind match {
      case ArtifactKind.Jar => _discover_component_from_jar(artifact.path, params, origin, log)
      case ArtifactKind.Car => _discover_component_from_car(artifact.path, params, origin, log, repositoryCoordinate = artifact.repositoryCoordinate)
      case ArtifactKind.CarDir => _discover_component_from_car_dir(artifact.path, params, origin, log)
      case ArtifactKind.Sar => _discover_component_from_sar(artifact.path, params, origin, log)
      case ArtifactKind.SarDir => _discover_component_from_sar_dir(artifact.path, params, origin, log)
    }

  private enum ArtifactKind {
    case Jar
    case Car
    case CarDir
    case Sar
    case SarDir
  }

  private case class Artifact(
    path: Path,
    kind: ArtifactKind,
    repositoryCoordinate: Option[(String, String)] = None
  )

  private def _discover_component_from_jar(
    jarpath: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog
  ): Seq[Component] =
    _discover_component_from_artifact(
      artifactname = jarpath.getFileName.toString,
      loaderclasspath = Seq(jarpath),
      scanclasspath = Seq(jarpath),
      params = params,
      origin = origin,
      log = log
    )

  private def _discover_component_from_car(
    carpath: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    sardescriptor: Option[GenericSubsystemDescriptor] = None,
    repositoryCoordinate: Option[(String, String)] = None
  ): Seq[Component] =
    _repository_result(
      _discover_component_from_car_c(carpath, params, origin, log, sardescriptor, repositoryCoordinate = repositoryCoordinate),
      params,
      log,
      s"[component-dir] car=${carpath.getFileName} invalid car"
    )

  private def _discover_component_from_car_c(
    carpath: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    sardescriptor: Option[GenericSubsystemDescriptor] = None,
    parentgeneration: Option[org.goldenport.cncf.component.cache.SourceGeneration] = None,
    repositoryCoordinate: Option[(String, String)] = None
  ): Consequence[Vector[Component]] = {
    org.goldenport.cncf.component.cache.ManagedArchiveCache.fromC(
      params.configuration, params.managedCacheRoot
    ).flatMap { cache =>
      val register = params.subsystem.systemNode.ownRuntimeResourceC
      val use: CarExtracted => Consequence[Vector[Component]] = { extracted =>
        _discover_component_from_car_common(
          extracted = extracted,
          artifactpath = carpath,
          params = params,
          origin = origin,
          log = log,
          sardescriptor = sardescriptor,
          sourcetype = sardescriptor.map(_ => "sar+car").getOrElse("car")
        )
      }
      parentgeneration match {
        case Some(parent) => cache.withRetainedEmbeddedCarC(carpath, parent, register)(use)
        case None => cache.withRetainedCarC(carpath, register, repositoryCoordinate)(use)
      }
    }
  }

  private def _discover_component_from_car_dir(
    cardir: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    sardescriptor: Option[GenericSubsystemDescriptor] = None
  ): Seq[Component] =
    _repository_result(
      _discover_component_from_car_dir_c(cardir, params, origin, log, sardescriptor),
      params,
      log,
      s"[component-dir] car-dir=${cardir.getFileName} invalid car-dir"
    )

  private def _discover_component_from_car_dir_c(
    cardir: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    sardescriptor: Option[GenericSubsystemDescriptor] = None
  ): Consequence[Vector[Component]] =
    CarExtractor.resolveDirectory(cardir).flatMap { extracted =>
      _discover_component_from_car_common(
        extracted = extracted,
        artifactpath = cardir,
        params = params,
        origin = origin,
        log = log,
        sardescriptor = sardescriptor,
        sourcetype = sardescriptor.map(_ => "sar+car-dir").getOrElse("car-dir")
      )
    }

  private[cncf] def admitCanonicalArchiveComponentsC(
    descriptor: ComponentDescriptor,
    archivepath: Path,
    artifactmetadata: Component.ArtifactMetadata,
    discovered: Vector[Component]
  ): Consequence[Vector[Component]] =
    _admit_archive_components_c(
      descriptor,
      archivepath,
      artifactmetadata,
      discovered
    )

  private def _admit_extracted_archive_components_c(
    extracted: CarExtracted,
    archivepath: Path,
    artifactmetadata: Component.ArtifactMetadata,
    discovered: Vector[Component]
  ): Consequence[Vector[Component]] =
    _admit_archive_components_c(
      extracted.descriptor,
      archivepath,
      artifactmetadata,
      discovered
    )

  private def _admit_archive_components_c(
    descriptor: ComponentDescriptor,
    archivepath: Path,
    artifactmetadata: Component.ArtifactMetadata,
    discovered: Vector[Component]
  ): Consequence[Vector[Component]] =
    descriptor.requireCanonicalIdentityC.flatMap { case (componentid, release) =>
      if (!artifactmetadata.componentId.contains(componentid) || artifactmetadata.version != release)
        if (!artifactmetadata.componentId.contains(componentid))
          Consequence.componentInvalid(
            s"CAR component metadata component ID mismatch: descriptor=${componentid.name}, metadata=${artifactmetadata.componentId.map(_.name).getOrElse("missing")}, archive=${archivepath}"
          )
        else
          Consequence.componentInvalid(
            s"CAR component metadata release mismatch: descriptor=$release, metadata=${artifactmetadata.version}, archive=${archivepath}"
          )
      else {
        val primaryparticipants = discovered.filterNot(_.isComponentletParticipant)
        primaryparticipants match {
          case Vector() =>
            Consequence.componentInvalid(
              s"CAR component primary participant is missing: descriptor=${componentid.name}, archive=${archivepath}"
            )
          case Vector(_, _, _*) =>
            Consequence.componentInvalid(
              s"CAR component primary participant is ambiguous: descriptor=${componentid.name}, primary-count=${primaryparticipants.size}, archive=${archivepath}"
            )
          case Vector(primary) if primary.core.componentId != componentid =>
            Consequence.componentInvalid(
              s"CAR component identity mismatch: descriptor=${componentid.name}, primary=${primary.core.componentId.name}, archive=${archivepath}"
            )
          case Vector(primary) =>
            // Keep the CAR declaration separate from runtime descriptors and SAR extensions.
            primary._set_archive_display_v2_abi(descriptor.extensions.get("displayV2Abi"))
            Consequence.success(discovered.map(_.withArtifactMetadata(artifactmetadata)))
        }
      }
    }

  private def _discover_component_from_car_common(
    extracted: CarExtracted,
    artifactpath: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    sardescriptor: Option[GenericSubsystemDescriptor],
    sourcetype: String
  ): Consequence[Vector[Component]] = {
    extracted.descriptor.requireCanonicalIdentityC.flatMap { case (componentid, carversion) =>
      _admit_sar_component_binding_c(sardescriptor, componentid, carversion, artifactpath).flatMap { _ =>
        val carname = extracted.descriptor.name.getOrElse(artifactpath.getFileName.toString.stripSuffix(".car"))
        val componentname = componentid.name
          ComponentDependencyResolver.resolve(
            extracted.root,
            componentname,
            params.subsystem.configuration
          ).flatMap { dependencies =>
            _discover_component_from_car_common(
              extracted,
              artifactpath,
              params,
              origin,
              log,
              sardescriptor,
              sourcetype,
              carname,
              carversion,
              componentname,
              componentid,
              dependencies
            )
          }
      }
    }
  }

  private def _admit_sar_component_binding_c(
    sardescriptor: Option[GenericSubsystemDescriptor],
    componentid: ComponentId,
    release: String,
    artifactpath: Path
  ): Consequence[Unit] =
    sardescriptor match {
      case Some(descriptor) if descriptor.componentBindings.nonEmpty =>
        if (descriptor.componentBindings.exists(binding =>
          binding.componentId.contains(componentid) && binding.componentVersion.contains(release)
        ))
          Consequence.success(())
        else
          Consequence.componentInvalid(
            s"SAR embedded CAR canonical binding mismatch: subsystem=${descriptor.subsystemName}, " +
              s"component=${componentid.name}, version=$release, artifact=$artifactpath"
          )
      case _ =>
        Consequence.success(())
    }

  private def _discover_component_from_car_common(
    extracted: CarExtracted,
    artifactpath: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    sardescriptor: Option[GenericSubsystemDescriptor],
    sourcetype: String,
    carname: String,
    carversion: String,
    componentname: String,
    componentid: ComponentId,
    dependencies: ComponentDependencyResolution
  ): Consequence[Vector[Component]] = try {
    val baseorigin = _component_origin_for_archive(
      repositorytype = origin.label,
      carname = carname,
      carversion = carversion,
      sardescriptor = sardescriptor,
      fallback = origin
    )
    val (effectiveextensions, effectiveconfig) =
      _effective_extensions_config(extracted.descriptor, sardescriptor)
    val artifactmetadata = Component.ArtifactMetadata(
      sourceType = sourcetype,
      name = carname,
      version = carversion,
      component = Some(componentname),
      subsystem = sardescriptor.map(_.subsystemName).orElse(extracted.descriptor.subsystemName),
      archivePath = Some(artifactpath.toString),
      effectiveExtensions = effectiveextensions,
      effectiveConfig = effectiveconfig,
      componentId = Some(componentid)
    )
    val componentparams =
      params.withComponentDescriptors(_component_descriptors_for_artifact(params, extracted.descriptor))
    // Component classes can load declared local dependencies after factory
    // discovery. The live component classes retain this loader for their
    // runtime lifetime, so closing it here would break deferred class loading.
    val componentloader = dependencies.componentClassLoader(
      Vector(extracted.componentMain),
      extracted.componentLibs,
      params.assemblyApiClassLoader.getOrElse(getClass.getClassLoader)
    )
    var retaincomponentloader = false
    try {
      val discover = () =>
        _discover_component_from_artifact_with_loader(
          artifactname = artifactpath.getFileName.toString,
          loader = componentloader,
          // Scan only the component's main archive. Dependency jars may contain
          // demo or builtin components that must not be treated as packaged
          // component definitions for this CAR.
          scanclasspath = Vector(extracted.componentMain),
          params = componentparams,
          origin = baseorigin,
          log = log
        ).toVector
      val components0 = discover()
      val result0 = _admit_extracted_archive_components_c(
        extracted,
        artifactpath,
        artifactmetadata,
        components0
      ).flatMap { components =>
      val collaboratorcomponents = components.collect {
        case comp: CollaboratorComponent => comp
      }
      if (collaboratorcomponents.isEmpty) {
        Consequence.success(components)
      } else {
      extracted.collaboratorClasspath match {
        case Some(paths) if paths.nonEmpty =>
          val collaboratorloader = CollaboratorClassLoader(paths)
          var retaincollaboratorloader = false
          try {
            CollaboratorFactory.create(collaboratorloader, paths) match {
              case Consequence.Success(collaborator) =>
                collaboratorcomponents.foreach { component =>
                  component.withCollaboratorClasspath(Some(paths))
                  component.setCollaborator(collaborator)
                }
                params.subsystem.registerComponentClassLoader(collaboratorloader)
                retaincollaboratorloader = true
                Consequence.success(components)
              case Consequence.Failure(conclusion) =>
                log.warn(s"[component-dir] artifact=${artifactpath.getFileName} collaborator init failed cause=${conclusion.show}")
                Consequence.Failure(conclusion)
            }
          } finally {
            if (!retaincollaboratorloader)
              try collaboratorloader.close()
              catch {
                case NonFatal(e) =>
                  log.warn(s"[component-dir] artifact=${artifactpath.getFileName} collaborator loader cleanup failed cause=${e.getMessage}")
              }
          }
        case _ =>
          log.warn(s"[component-dir] artifact=${artifactpath.getFileName} collaborator classpath missing")
          Consequence.componentInvalid(
            s"collaborator classpath is missing for component artifact: ${artifactpath.getFileName}"
          )
      }
      }
      }
      val result = result0
      result match {
        case Consequence.Success(_) =>
          params.subsystem.registerComponentClassLoader(componentloader)
          retaincomponentloader = true
        case Consequence.Failure(_) => ()
      }
      result
    } finally {
      if (!retaincomponentloader)
        try componentloader.close()
        catch {
          case NonFatal(e) =>
            log.warn(s"[component-dir] artifact=${artifactpath.getFileName} component loader cleanup failed cause=${e.getMessage}")
        }
    }
  } catch {
    case e: ComponentRepositoryDiscoveryFailure => Consequence.Failure(e.conclusion)
  }

  private def _discover_component_from_sar(
    sarpath: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog
  ): Seq[Component] =
    _repository_result(
      _discover_component_from_sar_c(sarpath, params, origin, log),
      params,
      log,
      s"[component-dir] sar=${sarpath.getFileName} invalid sar"
    )

  private def _discover_component_from_sar_c(
    sarpath: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog
  ): Consequence[Vector[Component]] = {
    org.goldenport.cncf.component.cache.ManagedArchiveCache.fromC(
      params.configuration, params.managedCacheRoot
    ).flatMap { cache =>
      cache.withRetainedSarC(sarpath, params.subsystem.systemNode.ownRuntimeResourceC) { (extracted, generation) =>
        _discover_component_from_sar_extracted(extracted, params, origin, log, Some(generation))
      }
    }
  }

  private def _discover_component_from_sar_dir(
    sardir: Path,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog
  ): Seq[Component] =
    _repository_result(
      SarExtractor.resolveDirectory(sardir).flatMap(
        _discover_component_from_sar_extracted(_, params, origin, log)
      ),
      params,
      log,
      s"[component-dir] sar-dir=${sardir.getFileName} invalid sar-dir"
    )

  private def _discover_component_from_sar_extracted(
    extracted: SarExtracted,
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    parentgeneration: Option[org.goldenport.cncf.component.cache.SourceGeneration] = None
  ): Consequence[Vector[Component]] = {
    if (extracted.carArtifacts.isEmpty && extracted.carDirectories.isEmpty) {
      log.warn(s"[component-dir] sar=${extracted.root.getFileName} contains no embedded component artifact")
      Consequence.success(Vector.empty)
    } else {
      for {
        fromcars <- _sequence_component_discovery(
          extracted.carArtifacts.sortBy(_.toString).toVector.map { car =>
            _discover_component_from_car_c(
              carpath = car,
              params = params,
              origin = origin,
              log = log,
              sardescriptor = Some(extracted.descriptor),
              parentgeneration = parentgeneration
            )
          }
        )
        fromcardirs <- _sequence_component_discovery(
          extracted.carDirectories.sortBy(_.toString).toVector.map { cardir =>
            _discover_component_from_car_dir_c(
              cardir = cardir,
              params = params,
              origin = origin,
              log = log,
              sardescriptor = Some(extracted.descriptor)
            )
          }
        )
      } yield SarComponentSelection.select(fromcars ++ fromcardirs, params.componentDescriptors)
    }
  }

  private def _sequence_component_discovery(
    values: Vector[Consequence[Vector[Component]]]
  ): Consequence[Vector[Component]] =
    values.foldLeft(Consequence.success(Vector.empty[Component])) { (result, value) =>
      for {
        components <- result
        discovered <- value
      } yield components ++ discovered
    }

  private def _repository_result(
    result: Consequence[Vector[Component]],
    params: ComponentCreate,
    log: BootstrapLog,
    message: String
  ): Vector[Component] =
    result match {
      case Consequence.Success(components) => components
      case Consequence.Failure(conclusion) if params.componentDescriptors.isEmpty =>
        log.warn(s"${message} cause=${conclusion.show}")
        Vector.empty
      case Consequence.Failure(conclusion) =>
        log.warn(s"${message} cause=${conclusion.show}")
        throw new ComponentRepositoryDiscoveryFailure(conclusion)
    }

  private def _looks_like_sar_dir(
    p: Path
  ): Boolean =
    GenericSubsystemDescriptor.looksLikeArchiveDirectory(p)

  private def _looks_like_car_dir(
    p: Path
  ): Boolean =
    ComponentDescriptorLoader.looksLikeArchiveDirectory(p)

  private def _effective_extensions_config(
    cardescriptor: ComponentDescriptor,
    sardescriptor: Option[GenericSubsystemDescriptor]
  ): (Map[String, String], Map[String, String]) = {
    val extensions = cardescriptor.extensions ++ sardescriptor.map(_.extensions).getOrElse(Map.empty)
    val config = cardescriptor.config ++ sardescriptor.map(_.config).getOrElse(Map.empty)
    (extensions, config)
  }

  private def _component_origin_for_archive(
    repositorytype: String,
    carname: String,
    carversion: String,
    sardescriptor: Option[GenericSubsystemDescriptor],
    fallback: ComponentOrigin
  ): ComponentOrigin =
    fallback match {
      case ComponentOrigin.Repository(_) =>
        val label = sardescriptor match {
          case Some(sar) =>
            s"${repositorytype}:sar:${sar.subsystemName}:${sar.version.getOrElse("0.1.0")}:car:${carname}:${carversion}"
          case None =>
            s"${repositorytype}:car:${carname}:${carversion}"
        }
        ComponentOrigin.Repository(label)
      case other =>
        other
    }

  private def _discover_component_from_artifact(
    artifactname: String,
    loaderclasspath: Seq[Path],
    scanclasspath: Seq[Path],
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog
  ): Seq[Component] =
    Using.resource(_class_loader_from_paths(loaderclasspath, getClass.getClassLoader)) { loader =>
      _discover_component_from_artifact_with_loader(
        artifactname = artifactname,
        loader = loader,
        scanclasspath = scanclasspath,
        params = params,
        origin = origin,
        log = log
      )
    }

  private def _discover_component_from_artifact_with_loader(
    artifactname: String,
    loader: URLClassLoader,
    scanclasspath: Seq[Path],
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog
  ): Seq[Component] = {
    val withorigin = params.withOrigin(origin)
    val classnames = _jar_class_names_from_paths(scanclasspath)
    if (classnames.isEmpty) {
      log.warn(s"[component-dir] artifact=${artifactname} contains no class entries")
      Vector.empty
    } else {
      val factorycomponents = _instantiate_factory_components(
        loader = loader,
        classnames = classnames,
        params = params,
        origin = origin,
        log = log,
        artifactname = artifactname,
        repositorytype = _component_dir_type
      )
      if (factorycomponents.nonEmpty) {
        factorycomponents
      } else {
        _build_sources(classnames, loader, origin, log, tolerant = true) match {
          case Consequence.Success(sources) =>
            _provide_components(sources, withorigin, log) match {
              case Consequence.Success(components) =>
                components.headOption match {
                  case Some(first) =>
                    val canonicalname =
                      params.componentDescriptors.headOption
                        .flatMap(x => x.componentName.orElse(x.name))
                        .getOrElse(first.core.name)
                    log.info(s"[component-dir] artifact=${artifactname} provides component=${canonicalname}")
                    Vector(first)
                  case None =>
                    log.warn(s"[component-dir] artifact=${artifactname} contains no valid components")
                    Vector.empty
                }
              case Consequence.Failure(conclusion) =>
                log.warn(s"[component-dir] component creation failed for artifact=${artifactname} cause=${conclusion.show}")
                Vector.empty
            }
          case Consequence.Failure(conclusion) =>
            log.warn(s"[component-dir] component discovery failed for artifact=${artifactname} cause=${conclusion.show}")
            Vector.empty
        }
      }
    }
  }

  private def _jar_class_names_from_paths(jars: Seq[Path]): Vector[String] =
    jars.flatMap(_jar_class_names).toVector

  private def _jar_class_names(jarpath: Path): Vector[String] = {
    Using.resource(new JarFile(jarpath.toFile)) { jar =>
      jar
        .entries()
        .asScala
        .filter(e => !e.isDirectory && e.getName.endsWith(".class"))
        .map(e => _class_name_from_entry(e.getName))
        .toVector
    }
  }

  private def _class_name_from_entry(entryname: String): String = {
    val withoutextension = entryname.substring(0, entryname.length - ".class".length)
    withoutextension.replace('/', '.')
  }

  private def _instantiate_factory_components(
    loader: URLClassLoader,
    classnames: Seq[String],
    params: ComponentCreate,
    origin: ComponentOrigin,
    log: BootstrapLog,
    artifactname: String,
    repositorytype: String
  ): Seq[Component] = {
    _find_factory_class(
      loader = loader,
      classnames = classnames,
      artifactname = artifactname,
      repositorytype = repositorytype
    ) match {
      case Some(factoryclass) => _create_components_from_factory(factoryclass, params.withOrigin(origin), log)
      case None => Vector.empty
    }
  }

  private[repository] def _find_factory_class(
    loader: URLClassLoader,
    classnames: Seq[String],
    artifactname: String,
    repositorytype: String
  ): Option[Class[_]] = {
    val factories = classnames.view.flatMap { classname =>
      _load_class(
        classname = classname,
        loader = loader,
        artifactname = artifactname,
        repositorytype = repositorytype
      ).flatMap { cls =>
        if (
          _is_factory_class(cls) &&
          !cls.isInterface &&
          !Modifier.isAbstract(cls.getModifiers) &&
          !cls.getName.endsWith("$") &&
          _has_public_noarg_constructor(cls)
        ) {
          Some(cls)
        } else {
          None
        }
      }
    }.toVector
    factories.sortBy(_factory_priority).headOption
  }

  // Host-composed factories may implement the same type while requiring
  // constructor dependencies. They are not reflection-discovery entry points.
  // Inspect metadata only; selected factory initialization must still fail closed.
  private def _has_public_noarg_constructor(cls: Class[_]): Boolean =
    if (!Modifier.isPublic(cls.getModifiers)) false
    else try {
      Modifier.isPublic(cls.getDeclaredConstructor().getModifiers)
    } catch {
      case _: NoSuchMethodException => false
      case _: SecurityException => false
    }

  private def _is_factory_class(cls: Class[_]): Boolean =
    classOf[Component.BundleFactory].isAssignableFrom(cls) ||
      classOf[Component.Factory].isAssignableFrom(cls)

  private def _factory_priority(
    factoryclass: Class[_]
  ): (Int, Int, String) = {
    val name = factoryclass.getName
    val bundlepenalty = if (classOf[Component.BundleFactory].isAssignableFrom(factoryclass)) 0 else 1
    val nestedpenalty = if (name.contains("$") || factoryclass.getEnclosingClass != null) 1 else 0
    (bundlepenalty, nestedpenalty, name)
  }

  private def _create_components_from_factory(
    factoryclass: Class[_],
    params: ComponentCreate,
    log: BootstrapLog
  ): Seq[Component] = {
    try {
      factoryclass.getDeclaredConstructor().newInstance() match {
        case factory: Component.BundleFactory =>
          val declarations =
            factory.primaryFactory.initializationParameterDeclarations ++
              factory.componentletFactories.flatMap(_.initializationParameterDeclarations)
          val effectiveparams = if (declarations.nonEmpty) params else params.copy(instanceMetadata = None)
          factory.createC(effectiveparams) match {
            case Consequence.Success(bundle) => bundle.participants
            case Consequence.Failure(conclusion) =>
              if (params.componentDescriptors.isEmpty) Vector.empty
              else throw new ComponentRepositoryDiscoveryFailure(conclusion)
          }
        case factory: Component.Factory =>
          val effectiveparams =
            if (factory.initializationParameterDeclarations.nonEmpty) params
            else params.copy(instanceMetadata = None)
          factory.createPrimaryC(effectiveparams) match {
            case Consequence.Success(component) => Vector(component)
            case Consequence.Failure(conclusion) =>
              if (params.componentDescriptors.isEmpty) Vector.empty
              else throw new ComponentRepositoryDiscoveryFailure(conclusion)
          }
      }
    } catch {
      case e: ComponentRepositoryDiscoveryFailure =>
        log.warn(s"component factory initialization failed for ${factoryclass.getName}: ${e.conclusion.display}")
        throw e
      case NonFatal(e) =>
        log.warn(s"component factory initialization failed for ${factoryclass.getName}: ${e.getMessage}")
        throw e
    }
  }

  private[repository] final class ComponentRepositoryDiscoveryFailure(
    val conclusion: Conclusion
  ) extends RuntimeException(conclusion.display)

  private def _load_class(
    classname: String,
    loader: URLClassLoader,
    artifactname: String,
    repositorytype: String
  ): Option[Class[_]] = {
    try {
      Some(Class.forName(classname, false, loader))
    } catch {
      case e: ClassNotFoundException =>
        _observe_component_load_error(classname, e, artifactname, repositorytype)
        None
      case e: NoClassDefFoundError =>
        _observe_component_load_error(classname, e, artifactname, repositorytype)
        None
      case e: LinkageError =>
        _observe_component_load_error(classname, e, artifactname, repositorytype)
        None
      case NonFatal(e) =>
        _observe_component_load_error(classname, e, artifactname, repositorytype)
        None
    }
  }

  private def _observe_component_load_error(
    classname: String,
    e: Throwable,
    artifactname: String,
    repositorytype: String
  ): Unit = {
    val taxonomy = e match {
      case _: ClassNotFoundException => Taxonomy.componentUnavailable
      case _: NoClassDefFoundError => Taxonomy.componentUnavailable
      case _: LinkageError => Taxonomy.componentInvalid
      case _ => Taxonomy.componentCorrupted
    }
    val observation = Observation.failure(
      taxonomy,
      Descriptor.Facet.ClassName(classname),
      Descriptor.Facet.Artifact(artifactname),
      Descriptor.Facet.RepositoryType(repositorytype),
      Descriptor.Facet.Exception(e)
    )
    val message = ObservationRender.warnMessage(observation)
    observe_warn(s"[component-dir] ignored class load error $message")
  }

  private def _discover_by_scan(
    loader: URLClassLoader,
    params: ComponentCreate,
    classdirs: Seq[Path],
    packageprefixes: Seq[String],
    log: BootstrapLog
  ): Consequence[Vector[Component]] = {
    _discover_components(loader, params, classdirs, packageprefixes, ComponentOrigin.Repository("component-dir"), log)
  }

  private def _discover_by_scan_ordered(
    loader: URLClassLoader,
    params: ComponentCreate,
    classdirs: Seq[Path],
    packageprefixes: Seq[String],
    log: BootstrapLog
  ): Consequence[Vector[Component]] = {
    val names = _discover_class_names(classdirs, packageprefixes)
    val normalized = _normalize_class_names(names)
    log.info(s"normalizedCandidatesCount=${normalized.size}")
    log.info(s"normalizedCandidates=${normalized.mkString(",")}")
    names.foreach { name =>
      val variants = _normalize_class_names(Vector(name))
      log.info(s"candidateNormalize: ${name} -> ${variants.mkString(",")}")
    }
    _discover_components_with_names(
      loader,
      params,
      normalized,
      ComponentOrigin.Repository("scala-cli"),
      log,
      tolerant = true
    )
  }

  private def _discover_components(
    loader: URLClassLoader,
    params: ComponentCreate,
    classdirs: Seq[Path],
    packageprefixes: Seq[String],
    origin: ComponentOrigin,
    log: BootstrapLog,
    tolerant: Boolean = false
  ): Consequence[Vector[Component]] = {
    val names = _discover_class_names(classdirs, packageprefixes)
    _discover_components_with_names(
      loader,
      params,
      names,
      origin,
      log,
      tolerant = tolerant
    )
  }

  private def _discover_components_with_names(
    loader: URLClassLoader,
    params: ComponentCreate,
    classnames: Seq[String],
    origin: ComponentOrigin,
    log: BootstrapLog,
    tolerant: Boolean
  ): Consequence[Vector[Component]] = {
    val withorigin = params.withOrigin(origin)
    for {
      sources <- _build_sources(classnames, loader, origin, log, tolerant)
      components <- _provide_components(sources, withorigin, log)
    } yield components
  }

  private def _discover_class_names(
    classdirs: Seq[Path],
    packageprefixes: Seq[String]
  ): Vector[String] = {
    val seen = mutable.Set.empty[String]
    classdirs.foreach { root =>
      _class_files(root).foreach { classfile =>
        val classname = _class_name(root, classfile)
        val basename = _base_class_name(classname)
        if (
          _is_discoverable_component_class(classname) &&
          _accept_class(basename, packageprefixes) &&
          !seen.contains(basename)
        ) {
          seen += basename
        }
      }
    }
    seen.toVector.sorted
  }

  private def _initialize_component(
    params: ComponentCreate
  )(
    comp: Component
  ): Component = {
    val core = Component.createScriptCore()
    comp.initialize(params.toInit(core))
    comp
  }

  private def _class_files(root: Path): Vector[Path] = {
    if (!Files.exists(root)) {
      Vector.empty
    } else {
      val stream = Files.walk(root)
      try {
        stream
          .iterator()
          .asScala
          .filter(p => Files.isRegularFile(p))
          .filter(p => p.toString.endsWith(".class"))
          .toVector
      } finally {
        stream.close()
      }
    }
  }

  private def _class_name(root: Path, classfile: Path): String = {
    val relative = root.relativize(classfile).toString
    val noext =
      if (relative.endsWith(".class")) {
        relative.substring(0, relative.length - ".class".length)
      } else {
        relative
      }
    noext.replace('/', '.').replace('\\', '.')
  }

  private def _normalize_class_names(
    names: Seq[String]
  ): Vector[String] = {
    val seen = mutable.Set.empty[String]
    val results = Vector.newBuilder[String]
    names.foreach { n =>
      val base = n.trim
      val stripped = base.stripPrefix("main.")
      val prefixed = if (base.startsWith("main.")) "" else s"main.${base}"
      val basecandidates = Vector(base, stripped, prefixed).filter(_.nonEmpty)
      val withdollar = basecandidates.map { c =>
        if (c.endsWith("$")) c else s"${c}$$"
      }
      val withoutdollar = basecandidates.map(_.stripSuffix("$"))
      val candidates = basecandidates ++ withdollar ++ withoutdollar
      candidates.foreach { c =>
        if (!seen.contains(c)) {
          seen += c
          results += c
        }
      }
    }
    results.result()
  }

  private def _base_class_name(name: String): String = {
    val base =
      if (name.endsWith("$")) {
        name.substring(0, name.length - 1)
      } else {
        name
      }
    val idx = base.indexOf('$')
    if (idx >= 0) {
      base.substring(0, idx)
    } else {
      base
    }
  }

  // Scala 3 compiles top-level declarations in Foo.scala to Foo$package classes.
  // They are implementation containers, never component or factory classes.
  private[repository] def _is_discoverable_component_class(name: String): Boolean =
    !name.matches(".*\\$package(?:\\$.*)?")

  private def _accept_class(
    name: String,
    packageprefixes: Seq[String]
  ): Boolean = {
    if (packageprefixes.isEmpty) {
      true
    } else {
      packageprefixes.exists(prefix => name.startsWith(prefix))
    }
  }

  private def _build_sources(
    classnames: Seq[String],
    loader: ClassLoader,
    origin: ComponentOrigin,
    log: BootstrapLog,
    tolerant: Boolean
  ): Consequence[Vector[ComponentSource]] =
    classnames.foldLeft(Consequence.success(Vector.empty[ComponentSource])) { (result, classname) =>
      result.flatMap { acc =>
        log.info(s"candidate class=${classname}")
        ComponentFactory.build(Seq(classname), loader, origin.label) match {
          case Consequence.Success(sources) =>
            sources.foreach {
              case ComponentSource.ClassDef(_, _) =>
                log.info(s"accepted component class=${classname}")
            }
            Consequence.success(acc ++ sources)
          case Consequence.Failure(conclusion) =>
            log.warn(s"failed to build source: ${classname} cause=${conclusion.show}")
            if (tolerant) {
              Consequence.success(acc)
            } else {
              Consequence.Failure(conclusion)
            }
        }
      }
    }

  private def _provide_components(
    sources: Seq[ComponentSource],
    params: ComponentCreate,
    log: BootstrapLog
  ): Consequence[Vector[Component]] =
    sources.foldLeft(Consequence.success(Vector.empty[Component])) { (result, source) =>
      result.flatMap { acc =>
        ComponentProvider.provide(source, params.subsystem, params.origin) match {
          case Consequence.Success(component) =>
            Consequence.success(acc :+ component)
          case Consequence.Failure(conclusion) =>
            log.warn(s"failed to instantiate component cause=${conclusion.show}")
            Consequence.Failure(conclusion)
        }
      }
    }
}

sealed trait ComponentSource {
  def origin: String
}

object ComponentSource {
  final case class ClassDef(
    componentClass: Class[_ <: Component],
    origin: String
  ) extends ComponentSource
}
