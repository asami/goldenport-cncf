package org.goldenport.cncf.config

import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import scala.util.control.NonFatal
import org.goldenport.Consequence
import org.goldenport.cncf.component.{ComponentDescriptor, ComponentDescriptorLoader, ComponentId}
import org.goldenport.cncf.component.repository.ComponentRepository
import org.goldenport.cncf.processexecution.{PackagedProcessProgramResources, ProcessCapabilityId, RuntimeProcessExecutionPlan, RuntimeProcessExecutionPlanCodec}
import org.goldenport.cncf.subsystem.{GenericSubsystemComponentBinding, GenericSubsystemDescriptor, SystemNode}
import org.goldenport.configuration.{ConfigurationBinding, ConfigurationBindingCollection, ConfigurationOrigin, ConfigurationValue}
import org.goldenport.configuration.ConfigurationValue.*
import org.goldenport.record.Record

/*
 * @since   Dec. 30, 2026
 * @version Dec. 30, 2026
 */
private[cncf] object PackagedProcessExecutionConfiguration {
  private case class Import(provider: ComponentId, group: String, capabilities: Set[String])
  private case class Home(enabled: Boolean, paths: Map[String, String], environment: Map[String, String])
  private def _installed_roots = Vector(ComponentRepository.defaultLocalComponentRepositoryDir(),
    ComponentRepository.defaultStandardRepositoryDir().resolve("car"))
  private def _operator_home = Path.of(sys.props.getOrElse("user.home", ".")).toAbsolutePath

  def admitC(
    original: Option[RuntimeProcessExecutionPlan],
    bindings: ConfigurationBindingCollection[CncfConfigurationTarget],
    selected: Option[GenericSubsystemDescriptor],
    repositories: Vector[ComponentRepository.Specification],
    node: SystemNode,
    trustedRoots: Vector[Path] = _installed_roots,
    trustedHome: Path = _operator_home
  ): Consequence[Option[RuntimeProcessExecutionPlan]] = for {
    configured <- bindings.binding(CncfConfigurationParameterCatalog.packagedProcessPrograms)
    result <- (_home(configured, trustedHome), selected) match {
      case (Some(value), Some(assembly)) =>
        _settings_c(value).flatMap { settings =>
          if (settings.isEmpty) Consequence.success(original)
          else _merge_c(original, assembly, repositories, settings, node, trustedRoots)
        }
      case _ => Consequence.success(original)
    }
  } yield result

  @annotation.tailrec
  private def _home(binding: Option[ConfigurationBinding[ConfigurationValue, CncfConfigurationTarget]],
    trustedhome: Path): Option[ConfigurationValue] =
    binding match {
      case Some(value) if value.provenance.origin == ConfigurationOrigin.Home &&
          value.provenance.sourceType.contains("file") &&
          _operator_file(value.provenance.sourceIdentity, trustedhome) => Some(value.value)
      case Some(value) => _home(value.overridden, trustedhome)
      case None => None
    }

  private def _operator_file(source: String, home: Path): Boolean =
    try {
      val path = Path.of(source)
      val root = home.toRealPath().resolve(".textus")
      val physical = path.toRealPath()
      path.isAbsolute && path.normalize().getParent == home.normalize().resolve(".textus") &&
        physical.getParent == root && Files.isRegularFile(physical)
    } catch {
      case NonFatal(_) => false
    }

  private def _settings_c(value: ConfigurationValue): Consequence[Map[(ComponentId, String), Home]] =
    value match {
      case ObjectValue(providers) if providers.size <= 32 =>
        _sequence(providers.toVector.sortBy(_._1)) { (name, provider) =>
            provider match {
              case ObjectValue(groups) if groups.size <= 32 => for {
                component <- ComponentId.parseC(name)
                bindings <- _sequence(groups.toVector.sortBy(_._1)) { (group, entry) =>
                  _home_entry_c(entry).map((component -> group) -> _)
                }
              } yield bindings
              case _ => Consequence.configurationInvalid("Invalid Home packaged process provider")
            }
        }.map(_.flatten.toMap)
      case _ => Consequence.configurationInvalid("Packaged process settings require a Home object")
    }

  private def _home_entry_c(value: ConfigurationValue): Consequence[Home] = value match {
    case ObjectValue(fields) if fields.keySet.subsetOf(Set("enabled", "paths", "environment")) => for {
      enabled <- fields.get("enabled") match {
        case Some(BooleanValue(value)) => Consequence.success(value)
        case _ => Consequence.configurationInvalid("Packaged process groups require explicit Home enablement")
      }
      paths <- _strings_c(fields.get("paths"))
      environment <- _strings_c(fields.get("environment"))
    } yield Home(enabled, paths, environment)
    case _ => Consequence.configurationInvalid("Invalid Home packaged process group")
  }

  private def _strings_c(value: Option[ConfigurationValue]): Consequence[Map[String, String]] = value match {
    case None => Consequence.success(Map.empty)
    case Some(ObjectValue(fields)) if fields.size <= 64 =>
      _sequence(fields.toVector) { (key, item) => item match {
        case StringValue(value) if key.matches("[A-Z][A-Z0-9_]*") &&
            value.nonEmpty && value.length <= 8192 && !value.exists(_.isControl) =>
          Consequence.success(key -> value)
        case _ => Consequence.configurationInvalid("Invalid Home packaged process value")
      }}.map(_.toMap)
    case _ => Consequence.configurationInvalid("Invalid Home packaged process values")
  }

  private def _merge_c(
    original: Option[RuntimeProcessExecutionPlan],
    assembly: GenericSubsystemDescriptor,
    repositories: Vector[ComponentRepository.Specification],
    settings: Map[(ComponentId, String), Home],
    node: SystemNode,
    trustedroots: Vector[Path]
  ): Consequence[Option[RuntimeProcessExecutionPlan]] = {
    val owners = assembly.componentBindings.flatMap(_.componentId).groupBy(identity)
    val development = ComponentRepository.developmentComponentClaims(repositories).valuesIterator.flatten.toSet
    val selected = assembly.componentBindings.flatMap(binding => binding.componentId.map(_ -> binding))
    selected.foldLeft(Consequence.success(original)) {
      case (prior, (owner, binding)) => prior.flatMap { plan =>
        _selected_archive(binding, assembly, repositories, development).flatMap(_trusted_archive(_, trustedroots)) match {
          case Some(archive) => ComponentRepository.withArchiveSourceReadC(archive) { pinned =>
            for {
              descriptor <- _descriptor_c(pinned, binding)
              imports <- _imports_c(descriptor.extensionBindings)
              result <- imports.foldLeft(Consequence.success(plan)) { (previous, dependency) =>
                previous.flatMap { current =>
                  settings.get(dependency.provider -> dependency.group) match {
                    case Some(home) if !home.enabled || owners(owner).size == 1 =>
                      _bind_c(current, owner, dependency, home, assembly, repositories, node, trustedroots, development)
                    case _ => Consequence.success(current)
                  }
                }
              }
            } yield result
          }
          case _ => Consequence.success(plan)
        }
      }
    }
  }

  private def _bind_c(
    original: Option[RuntimeProcessExecutionPlan],
    owner: ComponentId,
    dependency: Import,
    home: Home,
    assembly: GenericSubsystemDescriptor,
    repositories: Vector[ComponentRepository.Specification],
    node: SystemNode,
    trustedroots: Vector[Path],
    development: Set[(ComponentId, String)]
  ): Consequence[Option[RuntimeProcessExecutionPlan]] = for {
    plan <- original.fold(RuntimeProcessExecutionPlan.createC(Vector.empty, Map.empty))(Consequence.success)
    result <- if (!home.enabled && original.isEmpty) Consequence.success(None)
    else if (!home.enabled)
      _sequence(dependency.capabilities.toVector.sorted)(ProcessCapabilityId.parseC).flatMap { disabled =>
        plan.withPackagedProgramsC(owner, Vector.empty, disabled.toSet).map(Some(_))
      }
    else {
      val required = dependency.capabilities -- plan.admission.declaredProgramNames
      def _unavailable_(reason: String): Consequence[Option[RuntimeProcessExecutionPlan]] =
        _sequence(required.toVector.sorted)(ProcessCapabilityId.parseC).flatMap { ids =>
          plan.withPackagedProgramsC(owner, Vector.empty, Set.empty, ids.map(_ -> reason).toMap).map(Some(_))
        }
      if (required.isEmpty) Consequence.success(original)
      else {
        val prepared = assembly.componentBindings.filter(_.componentId.contains(dependency.provider)) match {
          case Vector(provider) =>
            _selected_archive(provider, assembly, repositories, development).flatMap(_trusted_archive(_, trustedroots)) match {
            case Some(archive) => ComponentRepository.withArchiveSourceReadC(archive) { pinned =>
              for {
                descriptor <- _descriptor_c(pinned, provider)
                group <- descriptor.extensionBindings.getRecord("processProgramExports")
                  .flatMap(_.getRecord(dependency.group))
                  .map(Consequence.success).getOrElse(Consequence.configurationInvalid("Unknown packaged process export"))
                resource <- _field_c(group, "programsResource")
                slots <- _export_slots_c(group)
                payload <- PackagedProcessProgramResources.readC(pinned, slots.map(_._2).toSet + resource)
                paths <- _sequence(home.paths.toVector)(_host_path_c)
                executables <- _sequence(slots) { (slot, path) =>
                  PackagedProcessProgramResources.installExecutableC(payload(path), node).map(file => slot -> file.toString)
                }
                text <- Consequence.run(Consequence.success(UTF_8.newDecoder().decode(ByteBuffer.wrap(payload(resource))).toString))
                programs <- RuntimeProcessExecutionPlanCodec.decodePackagedProgramsC(text, required,
                  executables.toMap, paths.toMap, home.environment)
              } yield programs
            }
            case _ => Consequence.serviceUnavailable("No admitted installed packaged process provider")
          }
          case _ => Consequence.serviceUnavailable("No unique packaged process provider")
        }
        prepared match {
          case Consequence.Success(programs) => plan.withPackagedProgramsC(owner, programs, Set.empty).map(Some(_))
          case Consequence.Failure(_) => _unavailable_("Selected packaged process program is unavailable")
        }
      }
    }
  } yield result

  private def _selected_archive(
    binding: GenericSubsystemComponentBinding,
    assembly: GenericSubsystemDescriptor,
    repositories: Vector[ComponentRepository.Specification],
    development: Set[(ComponentId, String)]
  ): Option[Path] = {
    val name = binding.componentName
    val root = Option.when(assembly.implicitRootComponentName.contains(binding.runtimeComponentName) &&
      assembly.path.toString.endsWith(".car"))(assembly.path)
    val overridden = binding.componentId.exists(id => binding.componentVersion.exists(v => development(id -> v)))
    if (overridden) None
    else {
      val selected = repositories.iterator.map { specification =>
      specification.resolveComponentArchivePath(name, binding.componentVersion) match {
        case Some(path) => Some(Some(path))
        case None if specification.resolveStaticComponentDescriptor(name).nonEmpty => Some(None)
        case None => None
      }
      }.collectFirst { case Some(resolved) => resolved }.flatten
      selected.filter(path => root.forall(_same_archive(_, path)))
    }
  }

  private def _same_archive(first: Path, second: Path): Boolean =
    try Files.isSameFile(first, second)
    catch { case NonFatal(_) => false }

  private def _trusted_archive(archive: Path, roots: Vector[Path]): Option[Path] =
    try {
      val canonical = archive.toRealPath()
      val trusted = canonical.toString.endsWith(".car") && Files.isRegularFile(canonical) && roots.exists { root =>
        Files.isDirectory(root) && canonical.startsWith(root.toRealPath())
      }
      Option.when(trusted)(canonical)
    } catch {
      case NonFatal(_) => None
    }

  private def _descriptor_c(archive: Path, binding: GenericSubsystemComponentBinding): Consequence[ComponentDescriptor] = for {
    descriptor <- ComponentDescriptorLoader.loadArchive(archive)
    actual <- descriptor.requireCanonicalIdentityC
    _ <- if (binding.componentId.contains(actual._1) && binding.componentVersion.contains(actual._2))
      Consequence.unit else Consequence.configurationInvalid("Packaged process CAR does not match the selected identity and version")
  } yield descriptor

  private def _imports_c(bindings: Record): Consequence[Vector[Import]] =
    bindings.getAny("processProgramImports") match {
      case None => Consequence.success(Vector.empty)
      case Some(_) => bindings.getVector("processProgramImports") match {
        case Some(entries) if entries.size <= 32 => _sequence(entries) {
          case record: Record if record.fields.map(_.key).toSet == Set("provider", "group", "capabilities") => for {
            rawprovider <- _field_c(record, "provider")
            provider <- ComponentId.parseC(rawprovider)
            group <- _field_c(record, "group")
            capabilities <- record.getVector("capabilities") match {
              case Some(values) if values.nonEmpty && values.size <= 64 && values.distinct == values &&
                  values.forall(_.isInstanceOf[String]) =>
                _sequence(values.collect { case name: String => name })(ProcessCapabilityId.parseC)
              case _ => Consequence.configurationInvalid("Invalid packaged process capability list")
            }
          } yield Import(provider, group, capabilities.map(_.value).toSet)
          case _ => Consequence.configurationInvalid("Invalid packaged process import")
        }
        case _ => Consequence.configurationInvalid("Invalid packaged process import list")
      }
    }

  private def _field_c(record: Record, name: String): Consequence[String] =
    record.getAny(name) match {
      case Some(value: String) if value.nonEmpty && value.length <= 256 && !value.exists(_.isControl) =>
        Consequence.success(value)
      case _ => Consequence.configurationInvalid("Invalid packaged process declaration field")
    }

  private def _export_slots_c(group: Record): Consequence[Vector[(String, String)]] =
    group.getRecord("executables") match {
      case Some(slots) if slots.fields.nonEmpty && slots.fields.size <= 16 =>
        _sequence(slots.fields) { field =>
          if (field.key.matches("[A-Z][A-Z0-9_]*")) _field_c(slots, field.key).map(field.key -> _)
          else Consequence.configurationInvalid("Invalid packaged executable slot")
        }
      case _ => Consequence.configurationInvalid("Invalid packaged executable bindings")
    }

  private def _host_path_c(entry: (String, String)): Consequence[(String, String)] =
    try {
      val path = Path.of(entry._2)
      if (!path.isAbsolute) Consequence.configurationInvalid("Packaged process executable path must be absolute")
      else {
        val canonical = path.toRealPath()
        if (Files.isRegularFile(canonical) && Files.isExecutable(canonical))
          Consequence.success(entry._1 -> canonical.toString)
        else Consequence.configurationInvalid("Packaged process executable is unavailable")
      }
    } catch {
      case NonFatal(_) => Consequence.configurationInvalid("Packaged process executable is unavailable")
    }

  private def _sequence[A, B](values: Vector[A])(f: A => Consequence[B]): Consequence[Vector[B]] =
    values.foldLeft(Consequence.success(Vector.empty[B])) { (prior, value) =>
      prior.flatMap(entries => f(value).map(entries :+ _))
    }
}
