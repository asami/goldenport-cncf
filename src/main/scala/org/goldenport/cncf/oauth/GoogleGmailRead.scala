package org.goldenport.cncf.oauth

import cats.free.Free
import org.goldenport.{Consequence, ConsequenceT}
import org.goldenport.cncf.unitofwork.{ExecUowM, UnitOfWorkOp}

/** Closed, inert Gmail reads. EAI owns eligibility, aggregate budgets and Material delivery. */
/**
  * @since   Nov. 27, 2026
  * @version Nov. 27, 2026
  */
object GoogleGmailRead {
  private[oauth] val _readonly_scope = "https://www.googleapis.com/auth/gmail.readonly"
  private val _root = "https://gmail.googleapis.com/gmail/v1/users/me"

  final class Response private[oauth] (val json: String) {
    override def toString: String = "GoogleGmailRead.Response(<redacted>)"
  }

  def listMessages(connectionId: String, afterEpochSecond: Long, beforeEpochSecond: Long,
    pageSize: Int, pageToken: Option[String], maxResponseBytes: Long): ExecUowM[Response] = {
    if (afterEpochSecond < 0 || beforeEpochSecond <= afterEpochSecond || beforeEpochSecond > java.time.Instant.MAX.getEpochSecond ||
        pageSize < 1 || pageSize > 500 || !Option(pageToken).exists(_.forall(_page_token)))
      ConsequenceT.fromConsequence(_invalid_c)
    else _program(connectionId, new ListMessages(afterEpochSecond, beforeEpochSecond,
      pageSize, pageToken, maxResponseBytes))
  }

  def threadMetadata(connectionId: String, threadId: String, maxResponseBytes: Long): ExecUowM[Response] =
    if (!_identifier(threadId)) ConsequenceT.fromConsequence(_invalid_c)
    else _program(connectionId, new ThreadMetadata(threadId, maxResponseBytes))

  def messageOriginal(connectionId: String, messageId: String, maxResponseBytes: Long): ExecUowM[Response] =
    if (!_identifier(messageId)) ConsequenceT.fromConsequence(_invalid_c)
    else _program(connectionId, new MessageOriginal(messageId, maxResponseBytes))

  private[oauth] sealed abstract class Request(val maxResponseBytes: Long) {
    private[oauth] def uri: String
    override final def toString: String = "GoogleGmailRead.Request(<redacted>)"
  }

  private final class ListMessages(after: Long, before: Long, size: Int, token: Option[String],
    limit: Long) extends Request(limit) {
    private[oauth] def uri: String = _root + "/messages?" + OAuthValidation.form(Vector(
      "q" -> s"after:$after before:$before", "maxResults" -> size.toString,
      "includeSpamTrash" -> "true", "fields" -> "messages(id,threadId),nextPageToken") ++ token.map("pageToken" -> _))
  }

  private final class ThreadMetadata(id: String, limit: Long) extends Request(limit) {
    private[oauth] def uri: String = _root + "/threads/" + id + "?" + OAuthValidation.form(Vector(
      "format" -> "metadata", "metadataHeaders" -> "From", "metadataHeaders" -> "To", "metadataHeaders" -> "Cc",
      "fields" -> "id,messages(id,threadId,internalDate,payload(headers))"))
  }

  private final class MessageOriginal(id: String, limit: Long) extends Request(limit) {
    private[oauth] def uri: String = _root + "/messages/" + id + "?" + OAuthValidation.form(Vector(
      "format" -> "full", "fields" -> "id,threadId,internalDate,payload"))
  }

  private def _program(connectionid: String, request: Request): ExecUowM[Response] =
    if (!Option(connectionid).exists(_.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) ||
        request.maxResponseBytes < 1 || request.maxResponseBytes > Int.MaxValue.toLong - 1)
      ConsequenceT.fromConsequence(_invalid_c)
    else ConsequenceT.liftF(Free.liftF[UnitOfWorkOp, Response](
      UnitOfWorkOp.OAuthConnectionExecute(OAuthConnectionRequest.gmailRead(connectionid, request))))

  private def _identifier(value: String): Boolean =
    Option(value).exists(_.matches("[A-Za-z0-9_-]{1,256}"))

  private def _page_token(value: String): Boolean =
    Option(value).exists(text => text.nonEmpty && text.length <= 2048 &&
      text.forall(c => !c.isControl && !Character.isSurrogate(c)))

  private def _invalid_c[A]: Consequence[A] = Consequence.argumentInvalid("Gmail read request is invalid")
}
