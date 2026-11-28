package org.ergoplatform.explorer.protocol

import org.ergoplatform.explorer.settings.YoloSettings
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should
import pureconfig.ConfigSource
import pureconfig.generic.auto._

class EmissionSpec extends AnyFlatSpec with should.Matchers {

  // the split and genesis value the services run with (explorer-core reference.conf)
  val yolo: YoloSettings = ConfigSource.default.at("protocol.yolo").loadOrThrow[YoloSettings]
  val emission           = new Emission(yolo)

  val Yolo: Long = constants.CoinsInOneErgo

  // Expected values recomputed by hand from the emission contract v1.5 schedule (37.5 / 18.75 / 9.375 YOLO, then the
  // 4.6875 YOLO tail), 4/3 split; same shape as the node's GET /emission/at/{height}:
  // (height, minerReward, treasuryReward, lpReward, blockReward, totalCoinsIssued, totalRemainCoins)
  val node: List[(Long, Long, Long, Long, Long, Long, Long)] = List(
    (0L, 0L, 0L, 0L, 0L, 0L, 177291250000000000L),
    (1L, 34875000000L, 1500000000L, 1125000000L, 37500000000L, 37500000000L, 177291212500000000L),
    (2L, 34875000000L, 1500000000L, 1125000000L, 37500000000L, 75000000000L, 177291175000000000L),
    (128L, 34875000000L, 1500000000L, 1125000000L, 37500000000L, 4800000000000L, 177286450000000000L),
    (525600L, 34875000000L, 1500000000L, 1125000000L, 37500000000L, 19710000000000000L, 157581250000000000L),
    (1051199L, 34875000000L, 1500000000L, 1125000000L, 37500000000L, 39419962500000000L, 137871287500000000L),
    (1051200L, 17437500000L, 750000000L, 562500000L, 18750000000L, 39419981250000000L, 137871268750000000L),
    (1051201L, 17437500000L, 750000000L, 562500000L, 18750000000L, 39420000000000000L, 137871250000000000L),
    (2102399L, 17437500000L, 750000000L, 562500000L, 18750000000L, 59129962500000000L, 118161287500000000L),
    (2102400L, 8718750000L, 375000000L, 281250000L, 9375000000L, 59129971875000000L, 118161278125000000L),
    (3153599L, 8718750000L, 375000000L, 281250000L, 9375000000L, 68984962500000000L, 108306287500000000L),
    (3153600L, 4359375000L, 187500000L, 140625000L, 4687500000L, 68984967187500000L, 108306282812500000L),
    (3153601L, 4359375000L, 187500000L, 140625000L, 4687500000L, 68984971875000000L, 108306278125000000L),
    (26258940L, 4359375000L, 187500000L, 140625000L, 4687500000L, 177291248437500000L, 1562500000L),
    (26258941L, 1453125000L, 62500000L, 46875000L, 1562500000L, 177291250000000000L, 0L),
    (26258942L, 0L, 0L, 0L, 0L, 177291250000000000L, 0L),
    (30000000L, 0L, 0L, 0L, 0L, 177291250000000000L, 0L)
  )

  "Emission" should "match the node's /emission/at split, reward and supply at every sampled height" in {
    node.foreach { case (h, miner, treasury, lp, block, issued, remain) =>
      withClue(s"height $h: ") {
        emission.splitAt(h) shouldBe EmissionSplit(treasury, lp, miner)
        emission.minerRewardAt(h) shouldBe miner
        emission.emissionAt(h) shouldBe block
        emission.issuedCoinsAfterHeight(h) shouldBe issued
        emission.remainingAfter(h) shouldBe remain
      }
    }
  }

  it should "end at height 26,258,941 with 177,291,250 YOLO mined, paid block by block" in {
    emission.terminalHeight shouldBe 26258941L
    emission.issuedCoinsAfterHeight(emission.terminalHeight) shouldBe 177291250L * Yolo
    emission.issuedCoinsAfterHeight(emission.terminalHeight - 1) should be < 177291250L * Yolo
    var sum = 0L
    var h   = 1L
    while (h <= emission.terminalHeight + 10) { sum += emission.emissionAt(h); h += 1 }
    sum shouldBe 177291250L * Yolo
  }

  it should "leave a last 1.5625 YOLO box and pay the lifetime shares of the v1.5 schedule" in {
    emission.remainingAfter(emission.terminalHeight - 1) shouldBe 1562500000L
    emission.splitAt(emission.terminalHeight) shouldBe EmissionSplit(62500000L, 46875000L, 1453125000L)
    emission.emissionAt(emission.terminalHeight) shouldBe 1562500000L
    var t = 0L; var l = 0L; var m = 0L
    var h = 1L
    while (h <= emission.terminalHeight) { val s = emission.splitAt(h); t += s.treasury; l += s.lp; m += s.miner; h += 1 }
    t shouldBe 7091650L * Yolo
    l shouldBe 5318737500000000L
    m shouldBe 164880862500000000L
  }

  it should "keep the arm constants exact: 37.5 YOLO halved by shifts, 4.6875 YOLO tail" in {
    Emission.rewardAt(1L) shouldBe 37500000000L
    Emission.rewardAt(1051199L) shouldBe 37500000000L
    Emission.rewardAt(1051200L) shouldBe 18750000000L
    Emission.rewardAt(2102399L) shouldBe 18750000000L
    Emission.rewardAt(2102400L) shouldBe 9375000000L
    Emission.rewardAt(3153599L) shouldBe 9375000000L
    Emission.rewardAt(3153600L) shouldBe 4687500000L
    Emission.rewardAt(26258941L) shouldBe 4687500000L
    Emission.InitialReward shouldBe 8L * Emission.MinReward
  }

  it should "leave total supply at 177,291,451 YOLO with the three other genesis boxes (100 + 100 + 1 YOLO)" in {
    // GET /utxo/genesis: emission box, treasury fund, LP fund, no-premine box
    val genesisBoxes = List(177291250000000000L, 100000000000L, 100000000000L, 1000000000L)
    genesisBoxes.head shouldBe yolo.genesisValue
    (emission.issuedCoinsAfterHeight(30000000L) + genesisBoxes.tail.sum) shouldBe 177291451L * Yolo
  }

  "Emission.split" should "round down treasury and LP and give the miner the residual, as emission.es" in {
    emission.split(999L) shouldBe EmissionSplit(39L, 29L, 931L)
    emission.split(1L) shouldBe EmissionSplit(0L, 0L, 1L)
  }

  it should "follow the configured percentages" in {
    val other = new Emission(yolo.copy(treasuryPercent = 12L, lpPercent = 6L))
    other.splitAt(1L) shouldBe EmissionSplit(4500000000L, 2250000000L, 30750000000L)
    other.issuedCoinsAfterHeight(1L) shouldBe 37500000000L
  }

  it should "refuse a split over 100 percent" in {
    an[IllegalArgumentException] should be thrownBy new Emission(yolo.copy(treasuryPercent = 60L, lpPercent = 50L))
  }
}
