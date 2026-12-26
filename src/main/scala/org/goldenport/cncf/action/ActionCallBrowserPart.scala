package org.goldenport.cncf.action

import java.nio.file.Path
import java.nio.charset.Charset
import java.time.{Clock, Duration, Instant, ZonedDateTime}
import cats.free.Free
import cats.syntax.flatMap.*
import cats.syntax.functor.*
import io.circe.Json
import org.goldenport.Consequence
import org.goldenport.ConsequenceT
import org.goldenport.observation.Cause
import org.goldenport.observation.Descriptor
import org.goldenport.id.UniversalId
import org.goldenport.record.Record
import org.goldenport.protocol.Property
import org.goldenport.protocol.operation.OperationResponse
import org.goldenport.http.HttpResponse
import org.goldenport.process.{ShellCommand, ShellCommandResult}
import org.goldenport.cncf.context.{
  ExecutionContext,
  ExecutionSchedulerMode,
  GlobalRuntimeContext,
  ScopeContext
}
import org.goldenport.cncf.resource.{
  ResourceContent,
  ResourceReference,
  ResourceTreeLimits,
  ResourceTreeQuery,
  ResourceTreeQueryResult,
  ResourceTreeReference,
  ResourceTreeSnapshot
}
import org.goldenport.cncf.unitofwork.{ExecUowM, UnitOfWork, UnitOfWorkAuthorization}
import org.goldenport.cncf.unitofwork.UnitOfWorkInterpreter
import org.goldenport.cncf.unitofwork.UnitOfWorkOp
import org.goldenport.cncf.embedded.{EmbeddedDataStore, EmbeddedStatement, EmbeddedUpdateResult}
import org.goldenport.cncf.security.{
  AggregateAuthorization,
  EntityAbacCondition,
  EntityAccessMode,
  EntityAccessRelation,
  EntityApplicationDomain,
  EntityAuthorizationProfile,
  EntityOperationKind,
  EntityUsageKind,
  OperationAccessPolicy,
  ServiceOperationModel
}
import org.goldenport.cncf.Program
import org.simplemodeling.model.datatype.{
  EntityCollectionId,
  EntityId,
  EntityRevision
}
import org.goldenport.cncf.datastore.{
  ComponentDataStore,
  DataStore,
  DataStoreComponentOwner
}
import org.goldenport.cncf.entity.{
  EntityConcurrencyPolicy,
  EntityConditionalTransition,
  EntityMutationExecutionPolicy,
  EntityConditionalTransitionResult,
  RevisionPreconditionPolicy,
  EntitySuccessorIntent
}
import org.goldenport.cncf.entity.EntityPersistent
import org.goldenport.cncf.entity.EntityPersistentCreate
import org.goldenport.cncf.entity.EntityPersistentUpdate
import org.goldenport.cncf.entity.EntityRecordSnapshot
import org.goldenport.cncf.entity.EntityRevisionCarrier
import org.goldenport.cncf.entity.EntityRevisionRepresentation
import org.goldenport.cncf.entity.EntitySnapshot
import org.goldenport.cncf.entity.EntityQuery
import org.goldenport.cncf.entity.EntitySearchScope
import org.goldenport.cncf.entity.EntityIdentityScope
import org.goldenport.cncf.entity.EntityVisibilityScope
import org.goldenport.cncf.entity.EntityCreateOptions
import org.goldenport.cncf.entity.CreateResult
import org.goldenport.cncf.entity.EntityStore
import org.goldenport.cncf.entity.SimpleEntityStorageShapePolicy
import org.goldenport.cncf.blob.{
  ContentReferenceAttachResult,
  ContentReferenceContent,
  ContentReferenceNormalizeResult,
  ContentRenderResult,
  InlineImageAttachResult,
  InlineImageContent,
  InlineImageNormalizeResult,
  InlineImageOccurrence
}
import org.goldenport.value.{ContentAttributes, ContentReferenceOccurrence}
import org.goldenport.cncf.directive.Query
import org.goldenport.cncf.directive.SearchResult
import org.goldenport.cncf.entity.aggregate.{
  AggregateEditContext,
  AggregateEditLockScope,
  AggregateEditOwner
}
import org.goldenport.cncf.metrics.EntityAccessMetricsRegistry
import org.goldenport.cncf.cli.RunMode
import org.goldenport.cncf.action.AggregateBehavior
import org.goldenport.cncf.information.InformationSpace
import org.goldenport.cncf.information.entity.Information
import org.goldenport.cncf.information.value.{
  InformationConflict,
  InformationFieldEvent,
  InformationIdentityBinding,
  InformationPublicationStatus,
  InformationResolutionCandidate,
  InformationValidationIssue
}
import org.goldenport.cncf.knowledge.{KnowledgeFrameId, KnowledgeWorkingSetSnapshot}
import org.goldenport.cncf.observability.{
  CallTreeValueSummary,
  ConclusionDiagnostics,
  DslChokepointContext,
  DslChokepointPhase,
  DslChokepointRunner
}
import org.goldenport.configuration.ConfigurationValue
import org.goldenport.configuration.Configuration
import org.goldenport.configuration.ConfigurationTrace
import org.goldenport.configuration.ResolvedConfiguration
import org.goldenport.configuration.source.file.ConfigTextDecoder
import org.goldenport.cncf.config.RuntimeFileConfigLoader
import org.goldenport.cncf.config.{
  ComponentConfigurationAccess,
  ComponentConfigurationKey,
  ComponentConfigurationResolution,
  ComponentConfigurationSources
}
import org.goldenport.cncf.processexecution.{
  ProcessExecutionAdmission,
  ProcessExecutionRequest,
  ProcessExecutionResult,
  ResolvedProcessExecution
}

/*
 * @since   Sep. 28, 2026
 * @version Sep. 28, 2026
 * @author  ASAMI, Tomoharu
 */
trait ActionCallBrowserPart extends ActionCallFeaturePart { self: ActionCall.Core.Holder =>
  protected final def view_space =
    component.map(_.viewSpace).getOrElse(Consequence.uninitializedState.RAISE)

  // Retain the existing entry point for downstream ActionCalls.
  protected final def browser = view_space

  protected final def view_load[A](
      collectionName: String,
    id: EntityId
  ): ExecUowM[A] =
    exec_from(view_load_c[A](collectionName, id))

  protected final def view_load_c[A](
      collectionName: String,
    id: EntityId
  ): Consequence[A] =
    consequence_with_calltree(
      "uow:view:load",
      _view_calltree_attributes("load", collectionName) + ("entity_id" -> id.print)
    ) {
      view_space.browser[A](collectionName).find_with_context(id)(using execution_context)
    }

  protected final def view_load_or_throw[A](
      collectionName: String,
    id: EntityId
  ): A =
    view_load_c[A](collectionName, id).TAKE

  protected final def view_load[A](
      collectionName: String,
      viewName: String,
    id: EntityId
  ): ExecUowM[A] =
    exec_from(view_load_c[A](collectionName, viewName, id))

  protected final def view_load_c[A](
      collectionName: String,
      viewName: String,
    id: EntityId
  ): Consequence[A] =
    consequence_with_calltree(
      "uow:view:load",
      _view_calltree_attributes("load", collectionName, Some(viewName)) + ("entity_id" -> id.print)
    ) {
      view_space.browser[A](collectionName, viewName).find_with_context(id)(using execution_context)
    }

  protected final def view_load_or_throw[A](
      collectionName: String,
      viewName: String,
    id: EntityId
  ): A =
    view_load_c[A](collectionName, viewName, id).TAKE

  protected final def view_search[A](
      collectionName: String,
    q: Query[?]
  ): ExecUowM[SearchResult[A]] =
    exec_from(view_search_c[A](collectionName, q))

  protected final def view_search_c[A](
      collectionName: String,
    q: Query[?]
  ): Consequence[SearchResult[A]] =
    consequence_with_calltree(
      "uow:view:search",
      _view_calltree_attributes("search", collectionName)
    ) {
      view_space.browser[A](collectionName).query_with_context(q)(using execution_context).map(
        _to_search_result(q, _)
      )
    }

  protected final def view_search_or_throw[A](
      collectionName: String,
    q: Query[?]
  ): SearchResult[A] =
    view_search_c[A](collectionName, q).TAKE

  protected final def view_search[A](
      collectionName: String,
      viewName: String,
    q: Query[?]
  ): ExecUowM[SearchResult[A]] =
    exec_from(view_search_c[A](collectionName, viewName, q))

  protected final def view_search_c[A](
      collectionName: String,
      viewName: String,
    q: Query[?]
  ): Consequence[SearchResult[A]] =
    consequence_with_calltree(
      "uow:view:search",
      _view_calltree_attributes("search", collectionName, Some(viewName))
    ) {
      view_space.browser[A](collectionName, viewName).query_with_context(q)(using execution_context)
        .map(_to_search_result(q, _))
    }

  protected final def view_search_or_throw[A](
      collectionName: String,
      viewName: String,
    q: Query[?]
  ): SearchResult[A] =
    view_search_c[A](collectionName, viewName, q).TAKE

  private def _to_search_result[A](
    q: Query[?],
    xs: Vector[A]
  ): SearchResult[A] =
    SearchResult(
      query = q,
      data = xs,
      totalCount = Some(xs.size),
      offset = q.offset,
      limit = q.limit,
      fetchedCount = xs.size
    )

  private def _view_calltree_attributes(
    operation: String,
    collectionname: String,
    viewname: Option[String] = None
  ): Map[String, String] =
    Map(
      "dsl" -> "uow",
      "operation" -> operation,
      "view" -> collectionname
    ) ++ viewname.map(x => Map("view_name" -> x)).getOrElse(Map.empty)
}
