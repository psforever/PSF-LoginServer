package net.psforever.actors.net

import akka.actor.Cancellable
import akka.actor.typed._
import akka.actor.typed.scaladsl.{ActorContext, Behaviors}
import akka.io.Udp

import java.net.InetSocketAddress
import java.security.{SecureRandom, Security}
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.jce.provider.BouncyCastleProvider

import scala.collection.concurrent.TrieMap
import scala.collection.mutable
import scala.concurrent.{ExecutionContext, ExecutionContextExecutor}
import scala.concurrent.duration._
import scodec.Attempt
import scodec.Attempt.{Failure, Successful}
import scodec.bits.{BitVector, ByteVector, HexStringSyntax}
import scodec.interop.akka.EnrichedByteVector
import net.psforever.objects.Default
import net.psforever.packet._
import net.psforever.packet.control._
import net.psforever.packet.crypto.{ClientChallengeXchg, ClientFinished, ServerChallengeXchg, ServerFinished}
import net.psforever.packet.game.packets._
import net.psforever.packet.crypto._
import net.psforever.packet.PacketCoding.CryptoCoding
import net.psforever.packet.game.packets.{ChangeFireModeMessage, CharacterInfoMessage, ChatMsg, KeepAliveMessage, PropertyOverrideMessage, SquadDetailDefinitionUpdateMessage}
import net.psforever.packet.reset.ResetSequence
import net.psforever.util.{Config, DiffieHellman, Md5Mac}

/**
  * `MiddlewareActor` sits between the raw UDP socket and the "main" actors
  * (either `LoginActor` or `SessionActor`)
  * and handles crypto and control packets.
  * The former side is called the outbound network (the clients); the former is called the inbound local (server).
  * This service sets up cryptography, it decodes incoming packets, it encodes, bundles, or splits outgoing packets,
  * and it handles things like requesting/resending lost packets.
  * Accurate operation of the service is mostly a product of the network being agreeable
  * and allowing packets to arrive correctly.
  * Various subroutines are used to keep track of the predicted offending packets.<br>
  * <br>
  * The cryptographic aspect of the service resolves itself first,
  * exchanging keys and passcodes and challenges between local and the network.
  * Most of this process occurs without any prior cryptographic setup,
  * relying on the validation of its own exchange to operate.
  * Afterwards its completion,
  * all raw data arriving from the network or leaving to the network will require a cipher
  * based on the previously exchanged data.
  * <br>
  * As packets arrive from local with the intention of being sent out towards the network terminus,
  * they will be pooled into a buffer.
  * Periodically, the buffer contents will be evaluated,
  * and packet data of enough quantity and combined length will be assembled into a singular packet bundle.
  * This bundle will be queued and dispatched towards the network.
  * If the outbound packets do not arrive at the network terminus correctly,
  * the network has a method of dispatching requests for identified missing packets.
  * This side of the communication will keep track of its previously dispatched packets for a "reasonable" amount of time
  * and will respond to those requests if possible by searching its catalog.<br>
  * <br>
  * If the inbound packets do not arrive correctly the first time,
  * after a while, requests for identified missing packets from the network source will occur.
  * Virtually all important packets have a sequence number that bestows on each packet an absolute delivery order.
  * Bundled packets have a subslot number that indicates the total number of subslot packets dispatched to this client
  * as well as the order in which the packets should have been received.
  * If a packet is out of sequence - a future packet, compared to what is being expected - it is buffered.
  * Should the expected packets show up out of order before the buffered is cleared,
  * everything sorts itself out.
  * Unresolved missing sequence entries will often lead to requests for missing packets with anticipated subslots.
  * If these requests do not resolve, there is unfortunately not much that can be done except grin and bear with it.
  */
object MiddlewareActor {
  Security.addProvider(new BouncyCastleProvider)

  /** Maximum packet size in bytes */
  final val MTU: Int = 440 //467

  def apply(
      socket: ActorRef[Udp.Command],
      sender: InetSocketAddress,
      next: (ActorRef[Command], InetSocketAddress, String) => Behavior[PlanetSidePacket],
      connectionId: String
  ): Behavior[Command] =
    Behaviors.setup(context => new MiddlewareActor(context, socket, sender, next, connectionId).start())

  sealed trait Command

  /** Receive incoming packet */
  final case class Receive(msg: ByteVector) extends Command

  /** Send outgoing packet */
  final case class Send(msg: PlanetSidePacket) extends Command

  /** Send outgoing packet as its hexadecimal directly */
  final case class Raw(msg: BitVector, exclusive: Boolean) extends Command
  object Raw {
    def apply(msg: BitVector): Raw = Raw(msg, exclusive = false)

    def apply(msg: ByteVector): Raw = Raw(msg.toBitVector, exclusive = false)

    def apply(msg: ByteVector, exclusive: Boolean): Raw = Raw(msg.toBitVector, exclusive)
  }

  /** Teardown connection */
  final case class Teardown() extends Command

  /** Close connection */
  final case class Close() extends Command

  /** ... */
  private case object ProcessQueue extends Command

  /** ... */
  private case object ProcessMissingSubslots extends Command

  /** ... */
  private case object ProcessFragmentStall extends Command

  /** Log inbound packets that are yet to be in proper order by sequence number */
  private case class InReorderEntry(packet: PlanetSidePacket, sequence: Int, time: Long)

  /**
    * All packets are bundled by themselves.
    * May as well just waste all of the cycles on your CPU, eh?
    */
  //noinspection ScalaUnusedSymbol
  private def allPacketGuard(packet: PlanetSidePacket): Boolean = true

  /**
    * `CharacterInfoMessage` packets are bundled by themselves.<br>
    * <br>
    * Super awkward special case.
    * Bundling `CharacterInfoMessage` with its corresponding `ObjectCreateDetailedMessage`,
    * which can occur during otherwise careless execution of the character select screen,
    * causes the character options to show blank slots and be unusable.
    */
  private def characterInfoMessageGuard(packet: PlanetSidePacket): Boolean = {
    packet.isInstanceOf[CharacterInfoMessage]
  }

  /** `KeepAliveMessage` packets are bundled by themselves. They're special. */
  private def keepAliveMessageGuard(packet: PlanetSidePacket): Boolean = {
    packet.isInstanceOf[KeepAliveMessage]
  }

  /** `SquadDetailDefinitionUpdateMessage` [sometimes] doesn't make for a good travel partner
    * as seen in issue #1176 and PR #1290 so deliver it alone */
  private def squadDetailDefinitionMessageGuard(packet: PlanetSidePacket): Boolean = {
    packet.isInstanceOf[SquadDetailDefinitionUpdateMessage]
  }

  /** `ChatMsg` [sometimes] causes the same issue as the squad packet above. Isolating for now */
  private def chatMsgGuard(packet: PlanetSidePacket): Boolean = {
    packet.isInstanceOf[ChatMsg]
  }

  /** `PropertyOverrideMessage` ptsd from other large packets causing issues when bundled */
  private def propertyOverrideMessageGuard(packet: PlanetSidePacket): Boolean = {
    packet.isInstanceOf[PropertyOverrideMessage]
  }

  /**
    * A function for blanking tasks related to inbound packet resolution.
    * Do nothing.
    * Wait to be told to do something.
    */
  private def doNothing(): Unit = {}
}

/**
  * MiddlewareActor sits between the raw UDP socket and the "main" actors (either login or session) and handles
  * crypto and control packets. This means it sets up cryptography, it decodes incoming packets,
  * it encodes, bundles and splits outgoing packets, it handles things like requesting/resending lost packets and more.
  */
class MiddlewareActor(
    context: ActorContext[MiddlewareActor.Command],
    socket: ActorRef[Udp.Command],
    sender: InetSocketAddress,
    next: (ActorRef[MiddlewareActor.Command], InetSocketAddress, String) => Behavior[PlanetSidePacket],
    connectionId: String
) {

  import MiddlewareActor._

  private implicit val ec: ExecutionContextExecutor = context.executionContext
  private implicit val executor: ExecutionContext   = context.executionContext

  private[this] val log = org.log4s.getLogger

  private var clientNonce: Long = 0

  private var serverMACBuffer: ByteVector = ByteVector.empty

  private val random = new SecureRandom()

  private var crypto: Option[CryptoCoding] = None

  private val nextActor: ActorRef[PlanetSidePacket] =
    context.spawnAnonymous(next(context.self, sender, connectionId), ActorTags(s"id=$connectionId"))

  /** Queue of incoming packets (plus sequence numbers and timestamps) that arrived in the wrong order */
  private val inReorderQueue: mutable.Queue[InReorderEntry] = mutable.Queue()

  /** Latest incoming sequence number */
  private var inSequence: Int = -1

  /** Latest incoming subslot number */
  private var inSubslot: Int = -1

  /** List of missing subslot numbers and attempts counter */
  private val inSubslotsMissing: mutable.Map[Int, Int] = TrieMap()

  /**
    * Reassembly state for the fragment channel (`SlottedMetaPacket` slots 4-7).
    * The client mirrors this with a single buffer per session (`SOEChannelDeliverInOrderPacket`, channel 1).
    * @see `workIncomingSlottedPacketContents`
    */
  private var smpFragmentAssembly: Option[SMPFragmentAssembler] = None

  /** the largest fragmented-message size accepted on the fragment channel */
  private val smpReassemblyLimitBytes: Int = Config.app.network.middleware.smpReassemblyLimit

  /** how long a partially assembled fragmented message may wait for its further fragments before it is dropped */
  private val smpFragmentStallTime: FiniteDuration = Config.app.network.middleware.smpReassemblyStallTime

  /**
    * Fragment channel (`SlottedMetaPacket` slots 4-7) frames held for strictly ordered delivery to
    * the reassembly, keyed by subslot. A frame may only be fed to the reassembly once no earlier
    * subslot can still arrive - the frames of one message reassembled in arrival order would read a
    * continuation fragment's leading bytes as its message's declared size.
    * @see `workIncomingFragmentContents`
    * @see `releaseFragmentFrames`
    */
  private val inFragmentOrder = new SMPFragmentOrder()

  /**
    * Subslots were given up on by the missing-subslot request machinery, and the fragment
    * frames affected by them have not been resolved yet. When normalcy resumes and the held
    * frames are released in order, a message under assembly that the release could not
    * complete is proven holed by one of the abandoned subslots (its missing bytes can never
    * arrive) and is dropped; a message the release *did* complete was unaffected by the gap
    * - its bytes sum to the declared size without the abandoned subslots - and stands.
    */
  private var fragmentAbandonsPending: Boolean = false

  /** Queue of outgoing packets used for bundling and splitting */
  private val outQueue: mutable.Queue[(PlanetSidePacket, BitVector)] = mutable.Queue()

  /** Queue of outgoing packets ready for sending */
  private val outQueueBundled: mutable.Queue[PlanetSidePacket] = mutable.Queue()

  /** Latest outbound sequence number */
  private var outSequence: Int = -1

  /**
    * Increment the outbound sequence number.
    * The previous sequence number is returned.
    * The fidelity of the sequence field in packets is 16 bits, so wrap back to 0 after 65535.
    * @return next sequence number
    */
  private def nextSequence: Int = {
    if (outSequence >= 0x8000) {
      send(ResetSequence(), Some(outSequence), crypto)
      performResetSequenceReset()
      0
    } else {
      outSequence += 1
      outSequence
    }
  }

  /** Latest outbound subslot number;
    * the current subslot is one less than this number
    */
  private var outSubslot = 0

  /**
    * Increment the outbound subslot number.
    * The previous subslot number is returned.
    * The fidelity of the subslot field in a `SlottedMetaPacket` is 16 bits, so wrap back to 0 after 65535.
    * @return
    */
  private def nextSubslot: Int = {
    val r = outSubslot
    if (outSubslot == 0xffff) {
      outSubslot = 0
    } else {
      outSubslot += 1
    }
    r
  }

  /**
   * When the sequence is reset,
   * the server resets both the expectant packet sequence id and the delivered packet sequence id
   * and gaslight the client to send packets using refreshed (delivered) id's.
   */
  private def performResetSequenceReset(): Unit = {
    outSequence = 0
    inSequence = 0
  }

  /**
    * Do not bundle these packets together with other packets
    */
  private val packetsBundledByThemselves: List[PlanetSidePacket => Boolean] = List(
    MiddlewareActor.keepAliveMessageGuard,
    MiddlewareActor.characterInfoMessageGuard,
    MiddlewareActor.squadDetailDefinitionMessageGuard,
    MiddlewareActor.chatMsgGuard,
    MiddlewareActor.propertyOverrideMessageGuard
  )

  private val smpHistoryLength: Int = Config.app.network.middleware.smpHistoryLength

  /** History of created `SlottedMetaPacket`s.
    * In case the client does not register receiving a packet by checking against packet subslot index numbers,
    * it will dispatch a `RelatedA` packet,
    * and the server will hopefully locate the packet where it has been backlogged.
    * The client will also dispatch a `RelatedB` packet to indicate the packet with the highest subslot received.
    * All packets with subslots less than that number have been received or will no longer be requested.
    * The client and server supposedly maintain reciprocating mechanisms.
    */
  private val preparedSlottedMetaPackets: Array[SlottedMetaPacket] = new Array[SlottedMetaPacket](smpHistoryLength)
  private var nextSmpIndex: Int                                    = 0
  private var acceptedSmpSubslot: Int                              = 0

  /** end of life stat */
  private var timesInReorderQueue: Int = 0

  /** end of life stat */
  private var timesSubslotMissing: Int = 0

  /** Delay for testing outbound packet evaluation (ms) */
  private val packetOutboundDelay: Long = Config.app.network.middleware.packetBundlingDelay.toMillis

  /** Delay between runs of the packet bundler/resolver timer (ms);
   * this is the same as `packetOutboundDelay` increased by the multiplier */
  private val packetProcessorDelay: FiniteDuration = Duration.apply(
    math.abs(packetOutboundDelay * Config.app.network.middleware.packetBundlingDelayMultiplier).toLong,
    "milliseconds"
  )

  /** How many bundles a single run of the bundling process may dispatch; at least one */
  private val packetBundlingDrainLimit: Int =
    math.max(1, Config.app.network.middleware.packetBundlingDrainLimit)

  /** Timer that handles the bundling and throttling of outgoing packets and resolves disorganized inbound packets */
  private var packetProcessor: Cancellable = Default.Cancellable

  /** how long packets that are out of sequential order wait for the missing sequence before being expedited (ms) */
  private val inReorderTimeout: FiniteDuration = Config.app.network.middleware.inReorderTimeout

  /** Timer that handles the bundling and throttling of outgoing packets requesting packets with known subslot numbers */
  private var subslotMissingProcessor: Cancellable = Default.Cancellable

  /** Timer that drops partially assembled fragmented messages whose remaining fragments never arrive */
  private var fragmentStallProcessor: Cancellable = Default.Cancellable

  /** the last time a fragment channel frame was fed to the reassembly */
  private var lastFragmentActivityNanos: Long = 0L

  /** how long to wait between repeated requests for packets with known missing subslot numbers (ms) */
  private val inSubslotMissingDelay: FiniteDuration = Config.app.network.middleware.inSubslotMissingDelay

  /** how many time to repeat the request for a packet with a known missing subslot number */
  private val inSubslotMissingNumberOfAttempts: Int = Config.app.network.middleware.inSubslotMissingAttempts

//formerly, CryptoSessionActor

  def start(): Behavior[Command] = {
    Behaviors.receiveMessagePartial {
      case Receive(msg) =>
        PacketCoding.unmarshalPacket(msg) match {
          case Successful(packet) =>
            packet match {
              case (ClientStart(nonce), _) =>
                clientNonce = nonce
                val serverNonce = Math.abs(random.nextInt())
                send(ServerStart(nonce, serverNonce), None, None)
                cryptoSetup()

              case (ClientHotStart(_, _), _) =>
                /*
                ClientHotStart is used to reuse an existing crypto session when switching from login to world
                When not handling it, it appears that the client will fall back to using ClientStart
                Do we need to implement this?
                */
                connectionClose()

              case (ConnectionClose(), _) =>
                /*
                indicates the user has willingly quit the game world
                we do not need to implement this
                 */
                Behaviors.same

              case _ =>
                log.warn(s"Unexpected packet type $packet in start (before crypto)")
                Behaviors.same
            }
          case Failure(unmarshalError) =>
            // There is a special case where no crypto is being used.
            // The only packet coming through looks like PingMsg. This is a hardcoded
            // feature of the client @ 0x005FD618
            PacketCoding.decodePacket(msg) match {
              case Successful(packet) =>
                packet match {
                  case worldPing: WorldPingMessage =>
                    // reflect the world ping packet back to the sender
                    send(worldPing)
                    Behaviors.same

                  case _: ChangeFireModeMessage =>
                    log.trace(s"What is this packet that just arrived? $msg")
                    //ignore
                    Behaviors.same

                  case _ =>
                    log.error(s"Unexpected non-crypto packet type $packet in start")
                    Behaviors.same
                }
              case Failure(decodeError) =>
                log.error(s"Could not decode packet in start: '$unmarshalError' / '$decodeError'")
                Behaviors.same
            }
        }

      case other =>
        log.error(s"Invalid message '$other' received in start")
        Behaviors.same
    }

  }

  private def cryptoSetup(): Behavior[Command] = {
    Behaviors
      .receiveMessagePartial[Command] {
        case Receive(msg) =>
          PacketCoding.unmarshalPacket(msg, None, CryptoPacketOpcode.ClientChallengeXchg) match {
            case Successful(packet) =>
              packet match {
                case (ClientChallengeXchg(time, challenge, p, g), Some(_)) =>
                  serverMACBuffer ++= msg.drop(3)
                  val dh              = DiffieHellman(p.toArray, g.toArray)
                  val clientChallenge = ServerChallengeXchg.getCompleteChallenge(time, challenge)
                  val serverTime      = System.currentTimeMillis() / 1000L
                  val randomChallenge = randomBytes(amount = 0xc)
                  val serverChallenge = ServerChallengeXchg.getCompleteChallenge(serverTime, randomChallenge)
                  serverMACBuffer ++= send(
                    ServerChallengeXchg(serverTime, randomChallenge, ByteVector.view(dh.publicKey))
                  ).drop(3)
                  cryptoFinish(dh, clientChallenge, serverChallenge)

                case _ =>
                  log.error(s"Unexpected packet type $packet in cryptoSetup")
                  connectionClose()
              }
            case Failure(e) =>
              log.error(s"Could not decode packet in cryptoSetup: $e")
              connectionClose()
          }
        case other =>
          log.error(s"Invalid message '$other' received in cryptoSetup")
          connectionClose()
      }
      .receiveSignal(onSignal)
  }

  private def cryptoFinish(dh: DiffieHellman, clientChallenge: ByteVector, serverChallenge: ByteVector): Behavior[Command] = {
    Behaviors
      .receiveMessagePartial[Command] {
        case Receive(msg) =>
          PacketCoding.unmarshalPacket(msg, None, CryptoPacketOpcode.ClientFinished) match {
            case Successful(packet) =>
              packet match {
                case (ClientFinished(_, clientPubKey, _), Some(_)) =>
                  serverMACBuffer ++= msg.drop(3)
                  val agreedKey = dh.agree(clientPubKey.toArray)
                  val agreedMessage = ByteVector("master secret".getBytes) ++ clientChallenge ++
                    hex"00000000" ++ serverChallenge ++ hex"00000000"
                  val masterSecret = new Md5Mac(ByteVector.view(agreedKey)).updateFinal(agreedMessage)
                  val mac          = new Md5Mac(masterSecret)
                  //TODO verify client challenge?
                  val serverChallengeResult = mac
                    .updateFinal(ByteVector("server finished".getBytes) ++ serverMACBuffer ++ hex"01", 0xc)
                  val encExpansion = ByteVector.view("server expansion".getBytes) ++ hex"0000" ++ serverChallenge ++
                    hex"00000000" ++ clientChallenge ++ hex"00000000"
                  val decExpansion = ByteVector.view("client expansion".getBytes) ++ hex"0000" ++ serverChallenge ++
                    hex"00000000" ++ clientChallenge ++ hex"00000000"
                  val expandedEncKey = mac.updateFinal(encExpansion, 64)
                  val expandedDecKey = mac.updateFinal(decExpansion, 64)

                  crypto = Some(
                    CryptoCoding(
                      new SecretKeySpec(expandedEncKey.take(20).toArray, "RC5"),
                      new SecretKeySpec(expandedDecKey.take(20).toArray, "RC5"),
                      expandedEncKey.slice(20, 36),
                      expandedDecKey.slice(20, 36)
                    )
                  )
                  send(ServerFinished(serverChallengeResult))
                  //try the queue processor loop
                  processQueue()
                  active()

                case other =>
                  log.error(s"Unexpected packet '$other' in cryptoFinish")
                  connectionClose()
              }
            case Failure(e) =>
              log.error(s"Could not decode packet in cryptoFinish: $e")
              connectionClose()
          }
        case other =>
          log.error(s"Invalid message '$other' received in cryptoFinish")
          connectionClose()
      }
      .receiveSignal(onSignal)
  }

//formerly, PacketCodingActor

  private def active(): Behavior[Command] = {
    Behaviors
      .receiveMessage[Command] {
        case Receive(msg) =>
          PacketCoding.unmarshalPacket(msg, crypto) match {
            case Successful((Ignore(data), _)) =>
              log.info(s"caught CryptoPacket Ignore with hex - $data")
            case Successful((packet, Some(sequence))) =>
              activeSequenceFunc(packet, sequence)
            case Successful((packet, None)) =>
              packet match {
                case _: PlanetSideResetSequencePacket =>
                  log.info(s"ResetSequence: ${msg.toHex}, inSeq: $inSequence, outSeq: $outSequence")
                case _ => ()
              }
              in(packet)
            case Failure(e) =>
              log.error(s"Could not decode $connectionId's packet: $e")
          }
          Behaviors.same

        case Send(packet) =>
          out(packet)
          Behaviors.same

        case Raw(msg, true)
          if System.currentTimeMillis() - lastOutboundEventTime > packetOutboundDelay =>
          outQueue.enqueue((KeepAliveMessage(), msg)) //caught by bundling isolation filter
          processOutQueueBundle()
          Behaviors.same

        case Raw(msg, true) =>
          outQueue.enqueue((KeepAliveMessage(), msg)) //caught by bundling isolation filter
          Behaviors.same

        case Raw(msg, false)
          if System.currentTimeMillis() - lastOutboundEventTime > packetOutboundDelay =>
          outQueue.enqueue((ActionResultMessage.Pass, msg))
          processOutQueueBundle()
          Behaviors.same

        case Raw(msg, false) =>
          outQueue.enqueue((ActionResultMessage.Pass, msg))
          Behaviors.same

        case ProcessQueue =>
          processQueue()
          Behaviors.same

        case ProcessMissingSubslots =>
          processRequestsForMissingSubslots()
          Behaviors.same

        case ProcessFragmentStall =>
          processFragmentStall()
          Behaviors.same

        case Teardown() =>
          send(TeardownConnection(clientNonce))
          close()

        case Close() =>
          close()
      }
      .receiveSignal(onSignal)
  }

  private def close(): Behavior[Command] = {
    outQueue
      .dequeueAll(_ => true)
      .foreach(p => send(smp(slot = 0, p._2.bytes), Some(nextSequence), crypto))
    connectionClose()
  }

  private val onSignal: PartialFunction[(ActorContext[Command], Signal), Behavior[Command]] = {
    case (_, PostStop) =>
      context.stop(nextActor)
      if (timesInReorderQueue > 0 || timesSubslotMissing > 0) {
        log.trace(s"out of sequence checks: $timesInReorderQueue, subslot missing checks: $timesSubslotMissing")
      }
      packetProcessor.cancel()
      subslotMissingProcessor.cancel()
      fragmentStallProcessor.cancel()
      inReorderQueue.clear()
      inSubslotsMissing.clear()
      inFragmentOrder.clear()
      Behaviors.same
  }

  /**
    * Decode and dispatch the contents of one `SlottedMetaPacket` frame.
    *
    * The frame's slot selects the channel (ground truth from the shipped 3.15.84 client:
    * `SOEChannelProcessSlottedPacket` derives `(opcode - 9) >> 2` and delivers through
    * `SOEChannelDeliverInOrderPacket`, which treats the two halves of the slot range differently):
    *
    * * slots 0-3 are the *plain* channel: every frame's contents are one complete message,
    *   decoded and dispatched directly;
    * * slots 4-7 are the *fragment* channel: a message that does not fit one frame is split
    *   across consecutive frames, the opening frame carrying a 4-byte big-endian `u32` that
    *   declares the size of the whole message followed by its first bytes, and later frames
    *   carrying the rest. The frames of the message are collected until the declared number
    *   of bytes is reached (the client's own reader collects exactly `min(remaining, available)`
    *   per frame and discards over-delivery), and the completed message is dispatched.
    *   Fragment frames are only ever handed to that reassembly in strict subslot order -
    *   a frame is held until no earlier subslot can still arrive - because a frame fed out of
    *   order would have its leading bytes misread as its message's declared size, corrupting
    *   both its own message and the next one to pass through the channel.
    *   The outbound twin of this scheme is `splitPacket`: its `00 00 <BE u16 size>`
    *   `HandleGamePacket` header reads as exactly this big-endian `u32`, which is how the
    *   stock-era wire data was framed.
    *
    * A failed decode of a plain-channel frame is a *permanently* undecodable packet (a type the
    * server can not marshal, or structural garbage): it is reported and discarded, never retained,
    * so one undecodable frame can not wedge later traffic behind it.
    *
    * @param slot    the SMP slot the frame arrived on
    * @param subslot the SMP sequence number of the frame
    * @param inner   the raw frame contents
    * @see `SMPFragmentAssembler`
    * @see `SMPFragmentOrder`
    * @see `workIncomingFragmentContents`
    * @see `in`
    */
  private def workIncomingSlottedPacketContents(slot: Int, subslot: Int, inner: ByteVector): Unit = {
    if (slot < 4) {
      //the plain channel: the frame is one complete message, as it has always been handled
      in(PacketCoding.decodePacket(inner))
    } else {
      //the fragment channel is order-sensitive; the frame joins the ordered hold and is fed to
      //the reassembly below only once its predecessors have all been accounted for
      if (inFragmentOrder.hold(slot, subslot, inner)) {
        releaseFragmentFrames()
      }
    }
  }

  /**
    * Release fragment channel frames for ordered reassembly.
    * Frames are only releaseable while no subslots are outstanding in the missing-subslot request
    * machinery: until every earlier subslot has arrived - and been held itself - or has been given
    * up on, a held frame might still be preceded by earlier fragments of its own message.
    */
  private def releaseFragmentFrames(): Unit = {
    inFragmentOrder.release(subslotsOutstanding = inSubslotsMissing.nonEmpty).foreach {
      case (slot, subslot, inner) =>
        workIncomingFragmentContents(slot, subslot, inner)
    }
  }

  /**
    * Feed one fragment channel frame - already arranged in subslot order - to the reassembly,
    * and dispatch the completed message.
    * The reassembly either recognizes the opening fragment of a message (4-byte big-endian
    * declared size) and starts collecting, absorbs the continuation of the message under
    * assembly (discarding any bytes beyond the declared size), or rejects the frame as stream
    * garbage; the message is decoded and dispatched the moment its declared number of bytes has
    * been collected.
    * @param slot    the SMP slot the frame arrived on
    * @param subslot the SMP sequence number of the frame
    * @param inner   the raw frame contents
    * @see `SMPFragmentAssembler`
    * @see `workIncomingSlottedPacketContents`
    * @see `in`
    */
  private def workIncomingFragmentContents(slot: Int, subslot: Int, inner: ByteVector): Unit = {
    lastFragmentActivityNanos = System.nanoTime()
    val assembler = smpFragmentAssembly.getOrElse(new SMPFragmentAssembler(smpReassemblyLimitBytes))
    assembler.append(inner) match {
      case SMPFragmentAssembler.Completed(message, fragments) =>
        smpFragmentAssembly = None
        stopFragmentStallChecks()
        if (fragments > 1) {
          log.info(
            s"reassembled a ${message.length} B message from $fragments fragmented SlottedMetaPacket frames (slot $slot, subslot $subslot)"
          )
        } else {
          log.debug(
            s"dispatched a ${message.length} B message from a single-fragment frame (slot $slot, subslot $subslot)"
          )
        }
        in(PacketCoding.decodePacket(message))
      case SMPFragmentAssembler.Waiting =>
        startFragmentStallChecks()
        if (smpFragmentAssembly.isEmpty) {
          log.info(
            s"collecting a ${assembler.declaredSize} B fragmented message (slot $slot, subslot $subslot)"
          )
          smpFragmentAssembly = Some(assembler)
        }
      case SMPFragmentAssembler.Rejected(reason) =>
        smpFragmentAssembly = None
        stopFragmentStallChecks()
        log.error(
          s"discarding SlottedMetaPacket fragment data (slot $slot, subslot $subslot) - $reason"
        )
    }
  }

  /**
    * Begin periodically checking a message under assembly for a stall.
    * The check is idempotent while one runs, and the scheduled check message is delivered
    * through the actor's mailbox like all the other periodic work.
    */
  private def startFragmentStallChecks(): Unit = {
    if (fragmentStallProcessor.isCancelled) {
      fragmentStallProcessor = context.system.scheduler.scheduleWithFixedDelay(
        smpFragmentStallTime,
        smpFragmentStallTime
      )(() => {
        context.self ! ProcessFragmentStall
      })
    }
  }

  /** Stop checking a message under assembly for a stall (none is under assembly) */
  private def stopFragmentStallChecks(): Unit = {
    if (fragmentStallProcessor != Default.Cancellable) {
      fragmentStallProcessor.cancel()
      fragmentStallProcessor = Default.Cancellable
    }
  }

  /**
    * Drop a partially assembled fragmented message whose remaining fragments never arrive.
    * A stalled assembly can never complete into a valid message; without its remaining frames it
    * instead absorbs the frames of the next message to pass through the fragment channel, so it is
    * discarded after `smpFragmentStallTime` without fragment activity (detected within one to two
    * stall periods). While subslots are outstanding, recovery belongs to the missing-subslot
    * request machinery and its give-up path, not to this check.
    */
  private def processFragmentStall(): Unit = {
    if (
      smpFragmentAssembly.exists(_.isActive) &&
      inSubslotsMissing.isEmpty &&
      System.nanoTime() - lastFragmentActivityNanos > smpFragmentStallTime.toNanos
    ) {
      smpFragmentAssembly = None
      stopFragmentStallChecks()
      log.warn(
        s"a fragmented message under assembly stalled without further fragments; discarding the partial message"
      )
    }
  }

  /** Handle incoming packet */
  private def in(packet: PlanetSidePacket): Behavior[Command] = {
    packet match {
      case packet: PlanetSideGamePacket =>
        nextActor ! packet
        Behaviors.same

      case packet: PlanetSideControlPacket =>
        packet match {
          case SlottedMetaPacket(slot, subslot, inner) =>
            activeSubslotsFunc(slot, subslot, inner)
            Behaviors.same

          case MultiPacket(packets) =>
            packets.foreach(p => in(PacketCoding.decodePacket(p)))
            Behaviors.same

          case MultiPacketEx(packets) =>
            packets.foreach(p => in(PacketCoding.decodePacket(p)))
            Behaviors.same

          case RelatedA(slot, subslot) =>
            val requestedSubslot = subslot - 1
            //the history ring is pre-sized and holds null slots until it fills, so the predicate must be null-safe
            preparedSlottedMetaPackets.find(p => p != null && p.subslot == requestedSubslot) match {
              case Some(_packet) =>
                outQueueBundled.enqueue(_packet)
              case None if requestedSubslot < acceptedSmpSubslot =>
                log.warn(
                  s"Client indicated an smp of slot $slot prior to $subslot that is no longer logged " +
                    s"(retransmit history holds $smpHistoryLength packets; raise network.middleware.smp-history-length if this recurs)"
                )
              case None =>
                log.warn(s"Client indicated an smp of slot $slot prior to $subslot that is not found")
            }
            Behaviors.same

          case RelatedB(_, subslot) =>
            acceptedSmpSubslot = subslot
            Behaviors.same

          case ControlSync(diff, _, _, _, _, _, fa, fb) =>
            // something to do with reliable packet transmission and resending
            // TODO Work around the 2038 problem; can't we just start at 0 again?
            val serverTick = math.min(System.currentTimeMillis(), 4294967295L)
            val nextDiff   = if (diff == 65535) 0 else diff + 1
            send(ControlSyncResp(nextDiff, serverTick, fa, fb, fb, fa))
            Behaviors.same

          case ConnectionClose() =>
            connectionClose()

          case TeardownConnection(_) =>
            connectionClose()

          case ClientStart(_) =>
            start()

          case ClientHotStart(_, _) =>
            /*
            ClientHotStart is used to reuse an existing crypto session when switching from login to world
            When not handling it, it appears that the client will fall back to using ClientStart
            Do we need to implement this?
            */
            connectionClose()

          case other =>
            log.warn(s"Unhandled control packet '$other'")
            Behaviors.same
        }

      case packet: PlanetSideCryptoPacket =>
        log.error(s"Unexpected crypto packet '$packet'")
        Behaviors.same

      case _: PlanetSideResetSequencePacket =>
        performResetSequenceReset()
        Behaviors.same
    }
  }

  private def in(packet: Attempt[PlanetSidePacket]): Unit = {
    packet match {
      case Successful(_packet) => in(_packet)
      case Failure(cause)      => log.error(s"Could not decode packet: ${cause.message}")
    }
  }

  private var lastOutboundEventTime: Long = 0L

  /** Handle outgoing packet */
  private def out(packet: PlanetSidePacket): Unit = {
    packet match {
      case packet: KeepAliveMessage =>
        send(packet)

      case _ =>
        /* Compact immediately to a byte array, freeing the SCodec packet tree objects */
        PacketCoding.encodePacket(packet).map(FastBits.compact) match {
          case Successful(payload)
            if System.currentTimeMillis() - lastOutboundEventTime > packetOutboundDelay =>
            outQueue.enqueue((packet, payload))
            processOutQueueBundle()
          case Successful(payload) =>
            outQueue.enqueue((packet, payload))
            retimePacketProcessorIfNotRunning()
          case Failure(cause) =>
            log.error(s"Could not encode $packet: ${cause.message}")
        }
    }
  }

  /**
    * Periodically deal with these concerns:
    * the bundling and throttling of outgoing packets
    * and the reordering of out-of-sequence incoming packets.
    */
  private def processQueue(): Unit = {
    inReorderQueueFunc()
    /* Drain up to `packetBundlingDrainLimit` bundles per run. processOutQueueBundle dispatches
       one bundle per call, so this budget governs how much of a backlog a single run clears,
       while the bundling delay governs how aggressively packets are coalesced into each
       bundle. The budget also bounds the loop, which therefore always terminates after a
       fixed number of iterations even if a queue fails to shrink. */
    var budget: Int = packetBundlingDrainLimit
    while (budget > 0 && (outQueueBundled.nonEmpty || outQueue.nonEmpty)) {
      processOutQueueBundle()
      budget -= 1
    }
  }

  /**
    * Outbound packets that have not been caught by other guards need to be bundled
    * and placed into `SlottedMetaPacket` messages.
    * Multiple packets in one bundle have to be placed into a `MultiPacketEx` message wrapper
    * before being placed into the `SlottedMetaPacket`.
    * Packets that are too big for the MTU must go on to be split into smaller portions that will be wrapped individually.
    * Once queued, the first bundle is dispatched to the network.
    */
  private def processOutQueueBundle(): Unit = {
    packetProcessor.cancel()
    packetProcessor = Default.Cancellable
    try {
      if (outQueueBundled.nonEmpty) {
        sendFirstBundle()
      } else if (outQueue.nonEmpty) {
        val bundle = {
          var length = 0L
          val (_, bundle) = outQueue.dequeueWhile {
            case (packet, payload) =>
              // packet length + MultiPacketEx header length
              val packetLength = payload.length + (
                if (payload.length < 2048) { 8L }         //256 * 8; 1L * 8
                else if (payload.length < 524288) { 16L } //65536 * 8; 2L * 8
                else { 32L }                              //4L * 8
              )
              length += packetLength

              if (packetsBundledByThemselves.exists { _(packet) }) {
                if (length == packetLength) {
                  length += MTU * 8
                  true // dequeue only packet
                } else {
                  false // dequeue later
                }
              } else {
                // Some packets may be larger than the MTU limit, in that case we dequeue anyway and split later
                // We deduct some bytes to leave room for SlottedMetaPacket (4 bytes) and MultiPacketEx (2 bytes + prefix per packet)
                length == packetLength || length <= (MTU - 6) * 8
              }
          }.unzip
          bundle
        }

        if (bundle.length == 1) {
          splitPacket(bundle.head) match {
            case Seq() =>
              //TODO is over-sized packet recovery possible?
              retimePacketProcessorIfWork()
            case data =>
              outQueueBundled.enqueueAll(data)
              sendFirstBundle()
          }
        } else {
          PacketCoding.encodePacket(MultiPacketEx(bundle.toVector.map(_.bytes))) match {
            case Successful(data) =>
              outQueueBundled.enqueue(smp(slot = 0, FastBits.toByteVector(data)))
              sendFirstBundle()
            case Failure(cause) =>
              log.error(s"could not bundle $bundle: ${cause.message}")
              //to avoid packets being lost, unwrap bundle and queue the packets individually
              bundle.foreach { packet =>
                outQueueBundled.enqueue(smp(slot = 0, packet.bytes))
              }
              sendFirstBundle()
          }
        }
      }
    } catch {
      case e: Throwable =>
        log.error(s"Outbound queue processing error: ${Option(e.getMessage).getOrElse(e.getClass.getSimpleName)}")
    }
  }

  /** what to do when a packet unmarshals properly and has a sequence number
    * @see `activeNormal`
    * @see `activeWithReordering`
    */
  private var activeSequenceFunc: (PlanetSidePacket, Int) => Unit = activeNormal

  /**
    * Properly handle the newly-arrived packet based on its sequence number.
    * If the packet is in the proper order, or is considered old, by its sequence number,
    * act on the packet immediately.
    * If the sequence if higher than the next one expected, indicating that some packets may have been missed,
    * put that packet to the side and active a resolution queue.
    * @param packet the packet
    * @param sequence the sequence number obtained from the packet
    */
  private def activeNormal(packet: PlanetSidePacket, sequence: Int): Unit = {
    if (sequence == inSequence + 1) {
      inSequence = sequence
      in(packet)
    } else if (sequence < inSequence) { //expedite this packet
      in(packet)
    } else if (sequence == inSequence) {
      log.warn("reported packet sequence matches previous packet sequence; nothing will happen?")
    } else {
      inReorderQueue.enqueue(InReorderEntry(packet, sequence, System.currentTimeMillis())) //first entry
      inReorderQueueFunc = processInReorderQueueTimeoutOnly
      activeSequenceFunc = activeWithReordering
      retimePacketProcessorIfNotRunning()
      log.trace("packet sequence in disorder")
    }
  }

  /**
    * Properly handle the newly-arrived packet based on its sequence number,
    * with an ongoing resolution queue for managing out of sequence packets.
    * If the packet is in the proper order, or is considered old, by its sequence number,
    * act on the packet immediately.
    * If the packet is considered a packet that was expected in the past,
    * attempt to clear it from the queue and test the resolution queue for further work.
    * If the sequence if higher than the next one expected, indicating that some packets may have been missed,
    * add it to the resolution queue.
    * Finally, act on the state of the resolution queue.
    * @param packet the packet
    * @param sequence the sequence number obtained from the packet
    */
  private def activeWithReordering(packet: PlanetSidePacket, sequence: Int): Unit = {
    if (sequence == inSequence + 1) {
      inSequence = sequence
      in(packet)
      processInReorderQueue()
    } else if (sequence < inSequence) { //expedite this packet
      inReorderQueue.filterInPlace(_.sequence == sequence)
      in(packet)
      inReorderQueueFunc = inReorderQueueTest
      inReorderQueueTest()
    } else if (sequence == inSequence) {
      //do nothing?
    } else {
      var insertAtIndex = 0
      val length        = inReorderQueue.length
      while (insertAtIndex < length && sequence >= inReorderQueue(insertAtIndex).sequence) {
        insertAtIndex += 1
      }
      inReorderQueue.insert(insertAtIndex, InReorderEntry(packet, sequence, System.currentTimeMillis()))
      processInReorderQueue()
    }
  }

  /** how to periodically respond to the state of the inbound reorder queue;
    * administered by the primary packet processor schedule
    * @see `inReorderQueueTest`
    * @see `processInReorderQueueTimeoutOnly`
    */
  private var inReorderQueueFunc: () => Unit = doNothing

  /**
    * Examine inbound packets that need to be reordered by sequence number and
    * pass all packets that are now in the correct order and
    * pass packets that have been kept waiting for too long in the queue.
    * Set the recorded inbound sequence number to belong to the greatest packet removed from the queue.
    * @see `processInReorderQueueTimeoutOnly`
    */
  private def processInReorderQueue(): Unit = {
    timesInReorderQueue += 1
    var currentSequence = inSequence
    val currentTime     = System.currentTimeMillis()
    val takenPackets = (inReorderQueue.indexWhere { currentTime - _.time > inReorderTimeout.toMillis } match {
      case -1 =>
        inReorderQueue
          .takeWhile { entry =>
            // Forward packet if next in sequence order
            if (entry.sequence == currentSequence + 1) {
              currentSequence = entry.sequence //already ordered by sequence, stays in order during traversal
              true
            } else {
              false
            }
          }
      case index =>
        // Forward all packets ahead of any packet that has been in the queue for 50ms
        val entries = inReorderQueue.take(index + 1)
        currentSequence = entries.last.sequence
        entries
    }).map(_.packet)
    inReorderQueue.dropInPlace(takenPackets.length)
    inSequence = currentSequence
    takenPackets.foreach { p =>
      inReorderQueueFunc = processInReorderQueueTimeoutOnly
      in(p)
    }
    retimePacketProcessorIfNotRunningIfWork()
  }

  /**
    * Examine inbound packets that need to be reordered by sequence number and
    * pass packets that have been kept waiting for too long in the queue.
    * Set the recorded inbound sequence number to belong to the greatest packet removed from the queue.
    * This may run during the scheduled check on the in-order queue after the outbound bundling process.
    */
  private def processInReorderQueueTimeoutOnly(): Unit = {
    timesInReorderQueue += 1
    val currentTime  = System.currentTimeMillis()
    val index        = inReorderQueue.indexWhere { currentTime - _.time > inReorderTimeout.toMillis }
    val takenPackets = inReorderQueue.take(index + 1)
    inReorderQueue.dropInPlace(takenPackets.length)
    takenPackets.foreach { p =>
      inReorderQueueFunc = inReorderQueueTest
      inSequence = p.sequence
      in(p.packet)
    }
  }

  /**
    * If the inbound reorder queue is empty, do no more work on it until work is available.
    * Otherwise, do work on whatever is at the front of the queue, and do not test again until explicitly requested.
    * Test the queue for more contents after removing content from it.
    */
  private def inReorderQueueTest(): Unit = {
    if (inReorderQueue.isEmpty) {
      inReorderQueueFunc = doNothing
      activeSequenceFunc = activeNormal
      log.trace("normalcy with packet sequence; resuming normal workflow")
      //do nothing
    } else {
      inReorderQueueFunc = processInReorderQueueTimeoutOnly
      processInReorderQueue()
    }
  }

  /** what to do with a `SlottedMetaPacket` control packet
    * @see `inSubslotNotMissing`
    * @see `inSubslotMissingRequests`
    */
  private var activeSubslotsFunc: (Int, Int, ByteVector) => Unit = inSubslotNotMissing

  /**
   * Start making requests for missing `SlottedMetaPackets`
   * if no prior requests were prepared.
   * Start the scheduled task and handle the dispatched requests.
   * @see `processRequestsForMissingSubslots`
   */
  def askForMissingSubslots(): Unit = {
    if (subslotMissingProcessor.isCancelled) {
      subslotMissingProcessor = context.system.scheduler.scheduleWithFixedDelay(
        inSubslotMissingDelay,
        inSubslotMissingDelay
      )(() => {
        context.self ! ProcessMissingSubslots
      })
      processRequestsForMissingSubslots() //perform immediately
    }
  }

  /**
    * What to do with a `SlottedMetaPacket` control packet normally.
    * The typical approach, when the subslot is the expected next number, is to merely receive the packet
    * and dispatch a confirmation.
    * When the subslot is farther ahead of what is expected,
    * requests need to be logged for the missing subslots.
    * @param slot the SMP slot (related to the opcode)
    * @param subslot the SMP subslot (related to the expected order of packets)
    * @param inner the contents of this SMP
    * @see `askForMissingSubslots`
    * @see `in`
    * @see `inSubslotMissingRequests`
    * @see `PacketCoding.decodePacket`
    * @see `RelatedB`
    */
  private def inSubslotNotMissing(slot: Int, subslot: Int, inner: ByteVector): Unit = {
    if (subslot == inSubslot + 1) {
      workIncomingSlottedPacketContents(slot, subslot, inner)
      send(RelatedB(slot % 4, subslot))
      inSubslot = subslot
    } else if (subslot > inSubslot + 1) {
      //the gap opens before the frame's contents are worked: the fragment channel's ordered
      //release decides by this request table whether a frame may be fed to the reassembly yet,
      //and a future frame must already see its missing predecessors registered below it
      ((inSubslot + 1) until subslot).foreach { s =>
        inSubslotsMissing.addOne((s, inSubslotMissingNumberOfAttempts))
      } //request missing SMP's
      inSubslot = subslot
      workIncomingSlottedPacketContents(slot, subslot, inner)
      activeSubslotsFunc = inSubslotMissingRequests
      askForMissingSubslots()
      log.trace("packet subslots in disorder; start requests")
    }
  }

  /**
   * Make requests for missing `SlottedMetaPackets`.
   * @see `inSubslotsMissingRequestFuncs`
   * @see `inSubslotsMissingRequestsFinished`
   * @see `RelatedA`
   */
  def processRequestsForMissingSubslots(): Unit = {
    timesSubslotMissing += inSubslotsMissing.size
    val subslotsAbandoned = mutable.ListBuffer[Int]()
    //iterate a snapshot: giving up on a subslot removes it from the request table during the pass
    inSubslotsMissing.toList.foreach {
      case (subslot, attempt) =>
        val value = attempt - 1
        if (value > 0) {
          inSubslotsMissing(subslot) = value
        } else {
          inSubslotsMissing.remove(subslot)
          subslotsAbandoned += subslot
        }
        send(RelatedA(0, subslot))
    }
    if (subslotsAbandoned.nonEmpty) {
      log.debug(
        s"subslots ${subslotsAbandoned.toList.sorted.mkString(", ")} went unrecovered after $inSubslotMissingNumberOfAttempts attempts"
      )
      //the frames below the abandoned subslots can now be resolved in order: whichever of them
      //belong to the message under assembly either complete it (the abandoned subslots carried
      //none of its bytes) or leave it holed (they carried some, and those bytes can never
      //arrive). The decision is made by byte arithmetic after the held frames are released -
      //not here - so a message whose every fragment arrived is not discarded just because an
      //unrelated, unrecovered plain-channel frame sat below it
      fragmentAbandonsPending = true
    }
    inSubslotsMissingRequestsFinished()
  }

  /**
    * What to do with an inbound `SlottedMetaPacket` control packet when the subslots are in disarray.
    * Whenever a subslot arrives prior to the current highest, and it was actually still outstanding,
    * it is recovered: removed from the request list and processed.
    * A frame below the current highest that was *not* outstanding anymore - a second copy of an
    * already-recovered subslot, arriving because the request repeats every retry - has already had
    * its contents dispatched (or discarded for good when the gap was given up on), and is dropped
    * instead of being processed a second time.
    * If the proper next subslot arrives, proceeding like normal is fine.
    * Do not, however, send any `ResultB` confirmations until no more requests are outstanding.
    * @param slot the SMP slot (related to the opcode)
    * @param subslot the SMP subslot (related to the expected order of packets)
    * @param inner the contents of this SMP
    * @see `in`
    * @see `inSubslotsMissingRequestsFinished`
    * @see `PacketCoding.decodePacket`
    */
  private def inSubslotMissingRequests(slot: Int, subslot: Int, inner: ByteVector): Unit = {
    if (subslot < inSubslot) {
      inSubslotsMissing.remove(subslot) match {
        case Some(_) =>
          //the frame was actually still outstanding; this is the copy that recovers it
          workIncomingSlottedPacketContents(slot, subslot, inner)
          inSubslotsMissingRequestsFinished(slot)
        case None =>
          //a copy of a subslot that was already recovered or given up on: already dispatched or
          //discarded once, and processing it again would duplicate that data
      }
    } else if (subslot > inSubslot + 1) {
      ((inSubslot + 1) until subslot).foreach { s =>
        inSubslotsMissing.addOne((s, inSubslotMissingNumberOfAttempts))
      } //request missing SMP's
      inSubslot = subslot
      workIncomingSlottedPacketContents(slot, subslot, inner)
    } else if (subslot == inSubslot + 1) {
      inSubslot = subslot
      workIncomingSlottedPacketContents(slot, subslot, inner)
    }
  }

  /**
    * If there are no more requests for missing subslots,
    * resume normal operations when acting upon inbound `SlottedMetaPacket` packets.
    * Fragment channel frames that were held while the gaps below them were being resolved can
    * now be released in order to the reassembly.
    * @param slot the optional slot to report the "first" `RelatedB` in a "while"
    */
  private def inSubslotsMissingRequestsFinished(slot: Int = 0): Unit = {
    if (inSubslotsMissing.isEmpty) {
      subslotMissingProcessor.cancel()
      activeSubslotsFunc = inSubslotNotMissing
      send(RelatedB(slot % 4, inSubslot)) //send a confirmation packet after all requested packets are handled
      releaseFragmentFrames()
      if (fragmentAbandonsPending) {
        fragmentAbandonsPending = false
        if (smpFragmentAssembly.exists(_.isActive)) {
          //every fragment frame below the frontier has now been fed to the reassembly in
          //subslot order, and the message under assembly still waits for bytes: they were
          //carried by abandoned subslots and can never arrive. Drop the partial message now,
          //before it absorbs the frames of the next message as continuation bytes - the next
          //genuine leader frame then re-establishes a clean assembly. (The rare cost of this
          //byte arithmetic is dropping a message whose remaining fragments were still in
          //flight beyond the whole request window - which the back-to-back fragment bursts
          //of this protocol do not produce.)
          smpFragmentAssembly = None
          stopFragmentStallChecks()
          log.warn(
            s"a fragmented message lost bytes to unrecovered subslots; discarding the partial message"
          )
        }
      }
      log.trace("normalcy with packet subslot order; resuming normal workflow")
    }
  }

  /**
    * Split packet into multiple chunks (if necessary).
    * Split packets are wrapped in a `HandleGamePacket` and sent as `SlottedMetaPacket4`.
    * The purpose of `SlottedMetaPacket4` may or may not be to indicate a split packet.
    */
  private def splitPacket(packet: BitVector): Seq[PlanetSideControlPacket] = {
    if (packet.length > (MTU - 4) * 8) {
      PacketCoding.encodePacket(HandleGamePacket(packet.bytes)) match {
        case Successful(data) =>
          data.grouped((MTU - 8) * 8).map(vec => smp(slot = 4, vec.bytes)).toSeq
        case Failure(cause) =>
          log.error(s"Could not split packet: ${cause.message}")
          Seq()
      }
    } else {
      Seq(smp(slot = 0, packet.bytes))
    }
  }

  /**
    * Create a new `SlottedMetaPacket` with the sequence number filled in and the packet added to the history.
    * @param slot the slot for this packet, which influences the type of SMP
    * @param data hexadecimal data, the encoded packets to be placed in the SMP
    * @return the packet
    */
  private def smp(slot: Int, data: ByteVector): SlottedMetaPacket = {
    val packet = SlottedMetaPacket(slot, nextSubslot, data)
    preparedSlottedMetaPackets.update(nextSmpIndex, packet)
    nextSmpIndex = (nextSmpIndex + 1) % smpHistoryLength
    packet
  }

  /**
    * Take the first fully-prepared packet from the queue of prepared packets and send it to the client.
    * Assign the dispatched packet the latest sequence number.
    * Do not call unless confident the the queue has at least one element.
    * @throws NoSuchElementException if there is no packet to dequeue
    * @see `SlottedMetaPacket`
    */
  private def sendFirstBundle(): Unit = {
    lastOutboundEventTime = System.currentTimeMillis()
    send(outQueueBundled.dequeue(), Some(nextSequence), crypto)
    retimePacketProcessorIfNotRunningIfWork()
  }

  private def send(packet: PlanetSideControlPacket): ByteVector = {
    send(packet, if (crypto.isDefined) Some(nextSequence) else None, crypto)
  }

  private def send(packet: PlanetSideCryptoPacket): ByteVector = {
    send(packet, Some(nextSequence), crypto)
  }

  private def send(packet: PlanetSideGamePacket): ByteVector = {
    send(packet, Some(nextSequence), crypto)
  }

  private def send(packet: PlanetSidePacket, sequence: Option[Int], crypto: Option[CryptoCoding]): ByteVector = {
    PacketCoding.marshalPacket(packet, sequence, crypto) match {
      case Successful(bits) =>
        val bytes = FastBits.toByteVector(bits)
        socket ! Udp.Send(bytes.toByteString, sender)
        bytes
      case Failure(e) =>
        log.error(s"Failed to encode packet ${packet.getClass.getSimpleName}: $e")
        ByteVector.empty
    }
  }

  /**
    * A random series of bytes used as a challenge value.
    * @param amount the number of bytes
    * @return a random series of bytes
    */
    //noinspection SameParameterValue
  private def randomBytes(amount: Int): ByteVector = {
    val array = Array.ofDim[Byte](amount)
    random.nextBytes(array)
    ByteVector.view(array)
  }

  /**
   * If the timer the timer for processing outbound packets is not currently running,
   * test if there are any packets waiting in certain messaging queues
   * for the chance to cancel, then restart, the timer for processing outbound packets.
   */
  private def retimePacketProcessorIfNotRunningIfWork(): Unit = {
    if (packetProcessor == Default.Cancellable || packetProcessor.isCancelled) {
      retimePacketProcessorIfWork()
    }
  }

  /**
   * If the timer the timer for processing outbound packets is not currently running,
   * test if there are any packets waiting in certain messaging queues
   * for the chance to cancel, then restart, the timer for processing outbound packets.
   */
  private def retimePacketProcessorIfNotRunning(): Unit = {
    if (packetProcessor == Default.Cancellable || packetProcessor.isCancelled) {
      retimePacketProcessor()
    }
  }

  /**
   * If there are any packets waiting in the following queues,
   * cancel, then restart, the timer for processing outbound packets.
   */
  private def retimePacketProcessorIfWork(): Unit = {
    if (outQueueBundled.nonEmpty || outQueue.nonEmpty || inReorderQueue.nonEmpty) {
      retimePacketProcessor()
    }
  }

  /**
   * Cancel, then restart, the timer for processing outbound packets.
   * Sends a message to the normal mailbox to signal processing activity.
   */
  private def retimePacketProcessor(): Unit = {
    packetProcessor.cancel()
    packetProcessor = context.system.scheduler.scheduleOnce(packetProcessorDelay, () => {
      context.self ! ProcessQueue
    })
  }

  /**
    * End client-server ops.
    * End messaging capabilities.
    */
  private def connectionClose(): Behavior[Command] = {
    smpFragmentAssembly = None
    stopFragmentStallChecks()
    inReorderQueue.clear()
    inSubslotsMissing.clear()
    inFragmentOrder.clear()
    send(ConnectionClose())
    Behaviors.stopped
  }
}
