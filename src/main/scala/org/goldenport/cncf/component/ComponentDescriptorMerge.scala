package org.goldenport.cncf.component

import org.goldenport.cncf.entity.runtime.{EntityMemoryPolicy, EntityRuntimeDescriptor, PartitionStrategy}
import org.goldenport.cncf.naming.NamingConventions
import org.goldenport.cncf.security.{EntityApplicationDomain, EntityUsageKind}

/*
 * Field-oriented merge of the descriptor packaged in a CAR (or supplied by a
 * development directory) and the descriptor generated into the Component class.
 *
 * The packaged declaration wins where it selects a value. Generated metadata
 * supplies everything the packaged declaration leaves open, together with the
 * model facts that only generated code can know: the collection ID used by the
 * generated codec and the revision model kind.
 *
 * The descriptor format has no presence marker for memory, partition, usage and
 * application-domain fields, so a packaged value equal to the format default is
 * treated as unspecified.
 *
 * @since   Dec. 22, 2026
 * @version Dec. 22, 2026
 * @author  ASAMI, Tomoharu
 */
private[component] object ComponentDescriptorMerge {
  private val _default_max_partitions = 64
  private val _default_max_entities_per_partition = 10000

  /*
   * packaged:  descriptors owned by the component's artifact
   * generated: descriptors declared by the Component class itself
   * adoptUnmatched: keep packaged Entities that the class does not declare
   */
  def merge(
    packaged: Vector[ComponentDescriptor],
    generated: Vector[ComponentDescriptor],
    adoptUnmatched: Boolean
  ): Vector[ComponentDescriptor] =
    packaged.headOption match {
      case None => generated
      case Some(head) =>
        val declared = generated.flatMap(_.entityRuntimeDescriptors)
        val candidates = packaged.flatMap(_.entityRuntimeDescriptors)
        val matched = declared.map { entity =>
          candidates.find(_same_entity(_, entity)).fold(entity)(mergeEntity(_, entity))
        }
        val unmatched =
          if (adoptUnmatched)
            candidates.filterNot(x => declared.exists(_same_entity(x, _))).distinct
          else
            Vector.empty
        val base = (packaged.tail ++ generated).foldLeft(head)(_merge_component)
        Vector(base.copy(entityRuntimeDescriptors = matched ++ unmatched))
    }

  def mergeEntity(
    packaged: EntityRuntimeDescriptor,
    generated: EntityRuntimeDescriptor
  ): EntityRuntimeDescriptor = {
    val entitykindsource =
      if (packaged.entityKindExplicit) packaged
      else if (generated.entityKindExplicit) generated
      else if (packaged.operationKindExplicit) packaged
      else generated
    val operationkindsource =
      if (packaged.operationKindExplicit) packaged
      else if (generated.operationKindExplicit) generated
      else entitykindsource
    val workingsetsource =
      if (packaged.workingSetPolicy.nonEmpty) packaged else generated
    generated.copy(
      memoryPolicy = _select(packaged.memoryPolicy, generated.memoryPolicy, EntityMemoryPolicy.LoadToMemory),
      partitionStrategy = _select(
        packaged.partitionStrategy,
        generated.partitionStrategy,
        PartitionStrategy.byOrganizationMonthUTC
      ),
      maxPartitions = _select(packaged.maxPartitions, generated.maxPartitions, _default_max_partitions),
      maxEntitiesPerPartition = _select(
        packaged.maxEntitiesPerPartition,
        generated.maxEntitiesPerPartition,
        _default_max_entities_per_partition
      ),
      workingSet = packaged.workingSet.orElse(generated.workingSet),
      workingSetPolicy = workingsetsource.workingSetPolicy,
      workingSetPolicySource = workingsetsource.workingSetPolicySource,
      schema = packaged.schema.orElse(generated.schema),
      aggregateNames = (generated.aggregateNames ++ packaged.aggregateNames).distinct,
      viewNames = (generated.viewNames ++ packaged.viewNames).distinct,
      entityKind = entitykindsource.entityKind,
      usageKind = _select(packaged.usageKind, generated.usageKind, EntityUsageKind.default),
      operationKind = operationkindsource.operationKind,
      applicationDomain = _select(
        packaged.applicationDomain,
        generated.applicationDomain,
        EntityApplicationDomain.default
      ),
      entityKindExplicit = entitykindsource.entityKindExplicit,
      operationKindExplicit = operationkindsource.operationKindExplicit,
      revisionModelKind = generated.revisionModelKind.orElse(packaged.revisionModelKind),
      revisionRepresentation = packaged.revisionRepresentation.orElse(generated.revisionRepresentation),
      concurrencyPolicy = packaged.concurrencyPolicy.orElse(generated.concurrencyPolicy)
    )
  }

  private def _merge_component(
    packaged: ComponentDescriptor,
    generated: ComponentDescriptor
  ): ComponentDescriptor =
    packaged.copy(
      name = packaged.name.orElse(generated.name),
      version = packaged.version.orElse(generated.version),
      componentName = packaged.componentName.orElse(generated.componentName),
      subsystemName = packaged.subsystemName.orElse(generated.subsystemName),
      componentlets = packaged.componentlets ++ generated.componentlets.filterNot(x =>
        packaged.componentlets.exists(y => NamingConventions.equivalentByNormalized(x.name, y.name))
      ),
      extensionBindings = generated.extensionBindings ++ packaged.extensionBindings,
      extensions = generated.extensions ++ packaged.extensions,
      config = generated.config ++ packaged.config,
      componentStyleSnapshot = packaged.componentStyleSnapshot.orElse(generated.componentStyleSnapshot)
    )

  private def _select[A](packaged: A, generated: A, default: A): A =
    if (packaged == default) generated else packaged

  private def _same_entity(
    lhs: EntityRuntimeDescriptor,
    rhs: EntityRuntimeDescriptor
  ): Boolean =
    NamingConventions.equivalentByNormalized(lhs.entityName, rhs.entityName) ||
      NamingConventions.equivalentByNormalized(lhs.collectionId.name, rhs.collectionId.name)
}
