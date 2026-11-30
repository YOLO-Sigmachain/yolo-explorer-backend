package org.ergoplatform.explorer.services

import cats.data.NonEmptyList
import cats.effect.concurrent.{Deferred, Ref}
import cats.effect.{ContextShift, IO, Resource}
import cats.syntax.parallel._
import eu.timepit.refined.refineV
import eu.timepit.refined.string.Url
import fs2.Stream
import io.circe.syntax._
import io.estatico.newtype.ops._
import org.ergoplatform.explorer.UrlString
import org.ergoplatform.explorer.settings.NetworkSettings
import org.http4s.Response
import org.http4s.client.Client
import org.scalacheck.Gen.Parameters
import org.scalacheck.rng.Seed

import org.scalatest._
import flatspec._
import matchers._

import scala.concurrent.ExecutionContext.Implicits.global

class ErgoNetworkFailoverSpec extends AnyFlatSpec with should.Matchers {

  import ErgoNetworkFailoverSpec._

  implicit val contextShift: ContextShift[IO] = IO.contextShift(global)

  val nodeA: UrlString = refineV[Url].unsafeFrom("http://1.1.1.1:9053").coerce[UrlString]
  val nodeB: UrlString = refineV[Url].unsafeFrom("http://1.1.1.2:9053").coerce[UrlString]

  val bestHeight = 10

  /** A failing node answers after this many failures, so that a retry loop without a bound still ends.
    */
  val failuresCap = 100

  val nodeInfoJson: String =
    nodeApiGenerator.generateNodeInfo
      .pureApply(Parameters.default, Seed(123L))
      .copy(fullHeight = bestHeight)
      .asJson
      .toString()

  def createFakeClient(
    nodes: NonEmptyList[UrlString],
    failing: Set[UrlString],
    attemptsRef: Ref[IO, List[UrlString]]
  ): Client[IO] = Client[IO] { req =>
    val node = nodes.find(n => req.uri.toString().startsWith(n.value.value)).get
    Resource.eval(attemptsRef.modify(xs => (node :: xs, xs.count(_ == node)))).flatMap { failuresBefore =>
      if (failing.contains(node) && failuresBefore < failuresCap)
        Resource.eval(IO.raiseError[Response[IO]](NodeDown(node)))
      else
        Resource.pure[IO, Response[IO]](Response[IO](body = Stream.emits(nodeInfoJson.getBytes)))
    }
  }

  /** Makes one `getBestHeight` call and returns its result with the nodes the call went to, in order.
    */
  def getBestHeight(
    nodes: NonEmptyList[UrlString],
    failing: Set[UrlString]
  ): (Either[Throwable, Int], List[UrlString]) =
    (for {
      attemptsRef <- Ref.of[IO, List[UrlString]](List.empty)
      client = createFakeClient(nodes, failing, attemptsRef)
      network  <- ErgoNetwork[IO](client, NetworkSettings(nodes, selfCheckIntervalRequests = 1000))
      result   <- network.getBestHeight.attempt
      attempts <- attemptsRef.get
    } yield (result, attempts.reverse)).unsafeRunSync()

  "Ergo network service" should "make one attempt and raise its error when the only node fails" in {
    val (result, attempts) = getBestHeight(NonEmptyList.of(nodeA), failing = Set(nodeA))
    attempts.size shouldBe 1
    result shouldBe Left(NodeDown(nodeA))
  }

  it should "fail over to the second node when the first one fails" in {
    val (result, attempts) = getBestHeight(NonEmptyList.of(nodeA, nodeB), failing = Set(nodeA))
    attempts shouldBe List(nodeA, nodeB)
    result shouldBe Right(bestHeight)
  }

  it should "try each node once and raise the last error when all nodes fail" in {
    val (result, attempts) = getBestHeight(NonEmptyList.of(nodeA, nodeB), failing = Set(nodeA, nodeB))
    attempts.size shouldBe 2
    attempts shouldBe List(nodeA, nodeB)
    result shouldBe Left(NodeDown(nodeB))
  }

  it should "make one attempt when the request succeeds" in {
    val (result, attempts) = getBestHeight(NonEmptyList.of(nodeA, nodeB), failing = Set.empty)
    attempts shouldBe List(nodeA)
    result shouldBe Right(bestHeight)
  }

  it should "send the next call to the second node after the first one failed" in {
    val nodes = NonEmptyList.of(nodeA, nodeB)
    val secondAttempts = (for {
      attemptsRef <- Ref.of[IO, List[UrlString]](List.empty)
      client = createFakeClient(nodes, Set(nodeA), attemptsRef)
      network  <- ErgoNetwork[IO](client, NetworkSettings(nodes, selfCheckIntervalRequests = 1000))
      _        <- network.getBestHeight
      _        <- attemptsRef.set(List.empty)
      _        <- network.getBestHeight
      attempts <- attemptsRef.get
    } yield attempts.reverse).unsafeRunSync()
    secondAttempts shouldBe List(nodeB)
  }

  it should "move a failed node back only once when two calls fail on it at the same time" in {
    val nodes = NonEmptyList.of(nodeA, nodeB)
    val thirdAttempts = (for {
      attemptsRef <- Ref.of[IO, List[UrlString]](List.empty)
      hitsOnA     <- Ref.of[IO, Int](0)
      bothOnA     <- Deferred[IO, Unit]
      // node A fails only once both calls have reached it, so both took their snapshot of the pool before any failure
      client = Client[IO] { req =>
        val node = nodes.find(n => req.uri.toString().startsWith(n.value.value)).get
        Resource.eval(attemptsRef.update(node :: _)).flatMap { _ =>
          if (node == nodeA)
            Resource.eval(
              hitsOnA
                .modify(k => (k + 1, k + 1))
                .flatMap(k => if (k == 2) bothOnA.complete(()) else IO.unit)
                .flatMap(_ => bothOnA.get)
                .flatMap(_ => IO.raiseError[Response[IO]](NodeDown(nodeA)))
            )
          else
            Resource.pure[IO, Response[IO]](Response[IO](body = Stream.emits(nodeInfoJson.getBytes)))
        }
      }
      network  <- ErgoNetwork[IO](client, NetworkSettings(nodes, selfCheckIntervalRequests = 1000))
      _        <- List(1, 2).parTraverse(_ => network.getBestHeight)
      _        <- attemptsRef.set(List.empty)
      _        <- network.getBestHeight
      attempts <- attemptsRef.get
    } yield attempts.reverse).unsafeRunSync()
    thirdAttempts shouldBe List(nodeB)
  }
}

object ErgoNetworkFailoverSpec {

  final case class NodeDown(url: UrlString) extends Exception(s"$url is down")
}
