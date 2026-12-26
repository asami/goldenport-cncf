package org.goldenport.cncf.repository

import org.goldenport.Consequence
import org.goldenport.record.Record
import org.goldenport.cncf.context.ExecutionContext
import org.goldenport.cncf.datastore.{Cursor, DataStore, QueryDirective, ResultRange, SearchResult, SearchableDataStore}
import org.goldenport.cncf.datastore.DataStoreSpace

/*
 * @since   Jan.  6, 2026
 *  version Jan. 10, 2026
 *  version Feb. 21, 2026
 *  version Mar. 11, 2026
 * @version May.  8, 2026
 * @author  ASAMI, Tomoharu
 */
trait RepositorySupport {
  protected def execution_Context: ExecutionContext = executionContext

  // Existing repository subclasses implement this abstract entry point.
  protected def executionContext: ExecutionContext

  protected final def unit_of_work = execution_Context.runtime.unitOfWork

  protected final def data_store: DataStoreSpace = execution_Context.dataStoreSpace

  // Retain the existing entry point for repository subclasses.
  protected final def datastore: DataStoreSpace = data_store

  // protected final def searchableDatastore: SearchableDataStore =
  //   unitOfWork.searchableDatastore.getOrElse(
  //     throw new IllegalStateException("SearchableDataStore is required for search operations")
  //   )

  protected final def search_records(
    collection: DataStore.CollectionId,
    directive: QueryDirective
  ): Consequence[SearchResult] = {
    given ExecutionContext = execution_Context
    data_store.search(collection, directive)
  }

  protected final def search_for_view(
    collection: DataStore.CollectionId,
    directive: QueryDirective
  ): Consequence[SearchResult] =
    search_records(collection, directive)

  protected final def map_records[A](
    result: SearchResult
  )(f: Record => A): (Vector[A], ResultRange, Option[Cursor]) =
    (result.records.map(f), result.range, result.cursor)

  // Retain the existing helper signatures for repository subclasses.
  protected final def unitOfWork = unit_of_work

  protected final def searchRecords(
    collection: DataStore.CollectionId,
    directive: QueryDirective
  ): Consequence[SearchResult] = search_records(collection, directive)

  protected final def searchForView(
    collection: DataStore.CollectionId,
    directive: QueryDirective
  ): Consequence[SearchResult] = search_for_view(collection, directive)

  protected final def mapRecords[A](
    result: SearchResult
  )(f: Record => A): (Vector[A], ResultRange, Option[Cursor]) = map_records(result)(f)
}
