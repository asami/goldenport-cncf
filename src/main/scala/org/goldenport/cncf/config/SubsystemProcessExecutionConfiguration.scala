package org.goldenport.cncf.config

import java.nio.file.{Files, Path}
import scala.util.control.NonFatal
import org.goldenport.Consequence
import org.goldenport.cncf.component.ComponentId
import org.goldenport.cncf.component.repository.ComponentRepository
import org.goldenport.cncf.subsystem.GenericSubsystemDescriptor
import org.goldenport.configuration.{ConfigurationBindingCollection, ConfigurationOrigin}
import org.goldenport.cncf.processexecution.{PackagedScalaToolPlan, RuntimeProcessExecutionPlan, RuntimeProcessExecutionPlanDeclaration, RuntimeProcessExecutionPlanDeclarationCodec}

/** Called only by the owning runtime preflight, before Component assembly. */
/*
 * @since Oct.  7, 2026
 *  version Oct. 27, 2026
 *  version Nov. 16, 2026
 * @version Dec. 20, 2026
 */
private[cncf] object SubsystemProcessExecutionConfiguration {
  def admitWithPackagedScalaToolsC(
    bindings: ConfigurationBindingCollection[CncfConfigurationTarget],
    selected: SubsystemInstanceId,
    ioDefaultMaximumBytes: Long,
    descriptor: Option[GenericSubsystemDescriptor],
    path: String = sys.env.getOrElse("PATH", "")
  ): Consequence[Option[RuntimeProcessExecutionPlan]] = for {
    plan <- admitC(bindings, selected, ioDefaultMaximumBytes)
    selector <- bindings.binding(CncfConfigurationParameterCatalog.packagedScalaTools)
    result <- selector match {
      case None => Consequence.success(plan)
      case Some(binding) if binding.target == CncfConfigurationTarget.SubsystemInstance.create(selected).TAKE => for {
        tokens <- _recipes_c(binding.value)
        mounted <- if (tokens.isEmpty) Consequence.success(plan) else for {
          _ <- if (binding.provenance.origin == ConfigurationOrigin.Resource &&
            binding.provenance.sourceType.contains(CncfAssemblyConfigurationProjection.ComponentDefaultsSourceType))
            Consequence.unit else Consequence.configurationInvalid("Only the selected CAR can opt in to packaged Scala tool recipes")
          owner <- ComponentId.parseC(PackagedScalaToolPlan.owner)
          host <- bindings.binding(CncfConfigurationParameterCatalog.subsystemProcessExecutionPlan)
          // A file plan owners list remains authoritative. An existing
          // program, including one with no grant, is never defaulted.
          allowed = !host.exists(_.provenance.sourceType.contains("file")) ||
            plan.exists(_.grants.get(owner).exists(_.nonEmpty))
          result <- if (!allowed) Consequence.success(plan) else for {
            base <- plan.fold(RuntimeProcessExecutionPlan.createC(Vector.empty, Map.empty))(Consequence.success)
            defaults <- _selected_car_c(descriptor, binding.provenance.sourceIdentity, owner, tokens) { archive =>
              PackagedScalaToolPlan.prepareC(archive, tokens, base.admission.packagedScalaToolExclusions, path)
            }
            configured <- base.withPackagedScalaToolsC(owner, defaults)
          } yield Some(configured)
        } yield result
      } yield mounted
      case _ => Consequence.configurationInvalid("Packaged Scala tools require the selected Subsystem")
    }
  } yield result

  private def _recipes_c(text: String): Consequence[Vector[String]] =
    if (text.length > 256)
      Consequence.configurationInvalid("Packaged Scala tool recipe list exceeds its bound")
    else io.circe.parser.decode[Vector[String]](text).fold(
      _ => Consequence.configurationInvalid("Packaged Scala tools require an array of recipe identifiers"),
      Consequence.success)

  private def _selected_car_c[A](descriptor: Option[GenericSubsystemDescriptor], source: String,
    owner: ComponentId, tokens: Vector[String])(use: Path => Consequence[A]): Consequence[A] =
    try {
      val archive = Path.of(source)
      val key = CncfConfigurationParameterCatalog.PACKAGED_SCALA_TOOLS_KEY
      // The winning key's provenance is independent of an external overlay
      // on the rest of the assembly descriptor.
      val selected = descriptor.filter(_.componentDefaultSources.get(key).contains(source))
      if (!archive.isAbsolute || !Files.isRegularFile(archive) || !archive.getFileName.toString.endsWith(".car") ||
        selected.isEmpty)
        Consequence.configurationInvalid("Packaged Scala tools require the actual selected CAR archive")
      else ComponentRepository.withArchiveSourceReadC(archive) { pinned =>
        GenericSubsystemDescriptor.loadComponentArchive(pinned).flatMap { current =>
          current.componentDescriptorOverrides match {
            case Vector(primary) => primary.requireCanonicalIdentityC.flatMap { case (component, release) =>
              if (component != owner || !selected.exists(_.componentBindings.exists(binding =>
                binding.componentId.contains(owner) && binding.componentVersion.contains(release))))
                Consequence.configurationInvalid("Packaged Scala tool CAR does not match the selected SmWorkflow component")
              else current.config.get(key).fold[Consequence[A]](
                Consequence.configurationInvalid("Selected CAR no longer declares its packaged Scala tool recipes")
              )(value => _recipes_c(value).flatMap { locked =>
                if (locked == tokens) use(pinned)
                else Consequence.configurationInvalid("Selected CAR packaged Scala tool recipes changed before admission")
              })
            }
            case _ => Consequence.configurationInvalid("Packaged Scala tools require one canonical CAR descriptor")
          }
        }
      }
    } catch {
      case NonFatal(_) => Consequence.configurationInvalid("Invalid selected CAR for packaged Scala tools")
    }

  def admitC(
    bindings: ConfigurationBindingCollection[CncfConfigurationTarget],
    selected: SubsystemInstanceId,
    ioDefaultMaximumBytes: Long = IoDefaultParameters.BUILTIN_MAXIMUM_BYTES.toLong
  ): Consequence[Option[RuntimeProcessExecutionPlan]] =
    bindings.binding(CncfConfigurationParameterCatalog.subsystemProcessExecutionPlan).flatMap {
      case None => Consequence.success(None)
      case Some(binding) => binding.target match {
        case target: CncfConfigurationTarget.SubsystemInstance if target.subsystem == selected &&
            binding.provenance.sourceType.contains("file") &&
            Set(ConfigurationOrigin.Home, ConfigurationOrigin.Project, ConfigurationOrigin.Cwd).contains(binding.provenance.origin) =>
          RuntimeProcessExecutionPlanDeclarationCodec.resolveIoDefaultsC(binding.value, ioDefaultMaximumBytes)
            .flatMap(_admit_plan_c(_, bindings, selected)).map(Some(_))
        case target: CncfConfigurationTarget.SubsystemInstance if target.subsystem == selected &&
            binding.provenance.origin == ConfigurationOrigin.Resource &&
            binding.provenance.sourceType.contains(CncfAssemblyConfigurationProjection.ComponentDefaultsSourceType) =>
          RuntimeProcessExecutionPlanDeclarationCodec.resolveIoDefaultsC(binding.value, ioDefaultMaximumBytes)
            .flatMap(_admit_plan_c(_, bindings, selected)).map(Some(_))
        case _ => Consequence.configurationInvalid("Process Execution requires a selected Subsystem file or CAR-default binding")
      }
    }

  private def _admit_plan_c(declaration: RuntimeProcessExecutionPlanDeclaration,
    bindings: ConfigurationBindingCollection[CncfConfigurationTarget],
    selected: SubsystemInstanceId): Consequence[RuntimeProcessExecutionPlan] =
    if (!declaration.usesHostJava) declaration.admitC(initialize = true)
    else bindings.binding(CncfConfigurationParameterCatalog.subsystemProcessJavaHome).flatMap {
      case None => declaration.admitC(initialize = true)
      case Some(binding) if binding.target == CncfConfigurationTarget.SubsystemInstance.create(selected).TAKE &&
          binding.provenance.sourceType.contains("file") &&
          Set(ConfigurationOrigin.Home, ConfigurationOrigin.Project, ConfigurationOrigin.Cwd).contains(binding.provenance.origin) =>
        declaration.admitC(initialize = true, configuredJavaHome = Some(binding.value))
      case _ => Consequence.configurationInvalid("Host Java requires a selected Subsystem file property")
    }
}
