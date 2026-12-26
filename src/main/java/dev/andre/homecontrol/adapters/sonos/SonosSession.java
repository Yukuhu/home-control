package dev.andre.homecontrol.adapters.sonos;

import dev.andre.homecontrol.adapters.sonos.protocol.SonosActions;
import dev.andre.homecontrol.adapters.sonos.protocol.SonosEndpoints;
import dev.andre.homecontrol.adapters.sonos.protocol.SonosUris;
import dev.andre.homecontrol.adapters.sonos.protocol.ZoneGroupState;
import dev.andre.homecontrol.adapters.support.DeviceCalls;
import dev.andre.homecontrol.adapters.support.ReconnectingPoller;
import dev.andre.homecontrol.adapters.upnp.protocol.PlayedItem;
import dev.andre.homecontrol.adapters.upnp.protocol.ProtocolInfo;
import dev.andre.homecontrol.adapters.support.RendererCommands;
import dev.andre.homecontrol.adapters.support.RendererFaultException;
import dev.andre.homecontrol.adapters.support.RendererStatePoller;
import dev.andre.homecontrol.adapters.support.StatePublisher;
import dev.andre.homecontrol.adapters.support.UnreachableLog;
import dev.andre.homecontrol.adapters.upnp.protocol.ServiceEndpoint;
import dev.andre.homecontrol.adapters.upnp.protocol.SoapClient;
import dev.andre.homecontrol.adapters.upnp.protocol.SoapFault;
import dev.andre.homecontrol.adapters.upnp.protocol.UpnpActions;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.GroupListing;
import dev.andre.homecontrol.core.GroupMember;
import dev.andre.homecontrol.core.SpeakerGroup;
import dev.andre.homecontrol.core.SpeakerTopology;
import dev.andre.homecontrol.core.UnsupportedActionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static dev.andre.homecontrol.adapters.sonos.protocol.SonosEndpoints.AV_TRANSPORT;
import static dev.andre.homecontrol.adapters.sonos.protocol.SonosEndpoints.AV_TRANSPORT_PATH;

/**
 * One Sonos room: transport through its group coordinator, volume on itself, grouping controls. Every
 * call goes through the capped {@link SoapClient}: to the registered address, or to a coordinator the
 * topology names, which {@link ZoneGroupState} only keeps at a private IP literal.
 */
public class SonosSession implements DeviceHandle, GroupListing {

    private static final String LOOK_UP_GROUPS = "look up the speaker groups";

    private static final Logger log = LoggerFactory.getLogger(SonosSession.class);
    /** Sonos: "Command not supported or not a coordinator". */
    private static final int NOT_COORDINATOR = 800;

    private final Device device;
    /** Why the player cannot be reached, said once at INFO after it was connected. */
    private final UnreachableLog unreachable;
    private final SonosSettings settings;
    private final SonosTimings timings;
    private final SoapClient soap;
    private final RendererCommands commands;
    private final Runnable onClosed;
    private final Clock clock;
    private final ReconnectingPoller poller;
    private final StatePublisher publisher;
    private final RendererStatePoller renderer;

    // Immutable, replaced wholesale by each topology read (the poll loop, or a command); never modified in place.
    @SuppressWarnings("java:S3077")
    private volatile ZoneGroupState topology;
    private volatile Instant topologyReadAt = Instant.EPOCH;
    // Immutable, written by the poll loop on connect; command threads only read it.
    @SuppressWarnings("java:S3077")
    private volatile ProtocolInfo sink = ProtocolInfo.UNKNOWN;
    /** True from a completed connect until a disconnect or close; commands and topology need it. */
    private volatile boolean live;
    /** After close() nothing reopens the session, not even a connect that finishes late. */
    private volatile boolean closed;

    public SonosSession(Device device, SonosProperties properties, HttpClient http,
                        Consumer<DeviceState> onChange, Runnable onClosed) {
        this(device, SonosTimings.from(properties), http, onChange, onClosed, Clock.systemUTC());
    }

    SonosSession(Device device, SonosTimings timings, HttpClient http,
                 Consumer<DeviceState> onChange, Runnable onClosed, Clock clock) {
        this.device = device;
        this.unreachable = new UnreachableLog(log, device);
        this.settings = SonosSettings.of(device);
        this.timings = timings;
        this.soap = new SoapClient(http, timings.commandTimeout());
        this.commands = new RendererCommands(soap, device.name());
        this.publisher = new StatePublisher(device.id(), DeviceState.initial(), onChange);
        this.renderer = new RendererStatePoller(device.id(), commands, publisher, timings.pollInterval(),
                timings.idlePollInterval());
        this.onClosed = onClosed;
        this.clock = clock;
        this.poller = new ReconnectingPoller("sonos-" + device.id(),
                timings.reconnectInitialDelay(), timings.reconnectMaxDelay(), new Link());
    }

    public void start() {
        publisher.announce();
        poller.start();
    }

    public String uuid() {
        return settings.uuid();
    }

    public void reconnectNow() {
        poller.reconnectNow();
    }

    @Override
    public DeviceState state() {
        return publisher.current();
    }

    @Override
    public Optional<SpeakerTopology> speakerTopology() {
        ZoneGroupState current = topology;
        if (current == null || closed || !live) {
            return Optional.empty();
        }
        List<SpeakerGroup> groups = current.groups().stream()
                .map(group -> new SpeakerGroup(group.coordinator(), group.visibleMembers().stream()
                        .sorted(Comparator.comparing(member -> !member.uuid().equals(group.coordinator())))
                        .map(member -> new GroupMember(member.uuid(), member.zoneName()))
                        .toList()))
                .filter(group -> !group.members().isEmpty())
                .toList();
        return Optional.of(new SpeakerTopology(settings.uuid(), groups));
    }

    @Override
    public void execute(Action action) {
        if (closed || !live) {
            throw DeviceCalls.notConnected(device.name());
        }
        try {
            switch (action) {
                case Action.PlayMedia(var url, var mimeType, var title, var subtitle) -> {
                    Action.PlayMedia forSonos = new Action.PlayMedia(SonosUris.forPlayback(url, mimeType),
                            mimeType, title, subtitle);
                    onCoordinator(coordinator -> commands.playUri(coordinator, sink, forSonos, "*"));
                    renderer.played(new PlayedItem(forSonos.url().toString(), title));
                }
                case Action.Pause _ -> onCoordinator(coordinator ->
                        commands.transport(coordinator, UpnpActions.pause(AV_TRANSPORT), "pause"));
                case Action.Resume _ -> onCoordinator(coordinator ->
                        commands.transport(coordinator, UpnpActions.play(AV_TRANSPORT), "resume playback"));
                case Action.Stop _ -> onCoordinator(coordinator ->
                        commands.transport(coordinator, UpnpActions.stop(AV_TRANSPORT), "stop playback"));
                case Action.SetVolume(var level) -> commands.setVolume(renderingControl(), level, 100);
                case Action.Mute(var muted) -> commands.setMute(renderingControl(), muted);
                case Action.JoinGroup(var memberId) -> join(memberId);
                case Action.LeaveGroup _ -> leave();
                case Action.PressKey _ -> throw unsupported("has no remote keys");
                case Action.OpenAppLink _ -> throw unsupported("cannot open app links");
                case Action.SelectInput _ -> throw unsupported("has no inputs");
                case Action.CastLoad _ -> throw unsupported("is not a Cast receiver");
                case Action.CastMessage _ -> throw unsupported("is not a Cast receiver");
            }
        } finally {
            poller.pollNow();
        }
    }

    private void join(String memberId) {
        ZoneGroupState current = commands.run(LOOK_UP_GROUPS, this::readTopology);
        ZoneGroupState.Group target = current.groupOf(memberId)
                .orElseThrow(() -> new ActionFailedException(device.name() + " cannot find that speaker; it may have left the network"));
        if (target.contains(settings.uuid())) {
            return;
        }
        String name = target.coordinatorMember().map(ZoneGroupState.Member::zoneName).orElse("that group");
        commands.transport(own(AV_TRANSPORT_PATH, AV_TRANSPORT),
                UpnpActions.setAvTransportUri(AV_TRANSPORT, SonosUris.groupWith(target.coordinator()), ""), "join " + name);
        topologyReadAt = Instant.EPOCH;
    }

    private void leave() {
        ZoneGroupState current = commands.run(LOOK_UP_GROUPS, this::readTopology);
        boolean alone = current.groupOf(settings.uuid()).map(group -> group.visibleMembers().size() <= 1).orElse(true);
        if (alone) {
            return;
        }
        commands.transport(own(AV_TRANSPORT_PATH, AV_TRANSPORT),
                UpnpActions.becomeCoordinatorOfStandaloneGroup(AV_TRANSPORT), "leave the group");
        topologyReadAt = Instant.EPOCH;
    }

    private ZoneGroupState readTopology() throws IOException, SoapFault {
        String xml = soap.call(own(SonosEndpoints.ZONE_GROUP_TOPOLOGY_PATH, SonosEndpoints.ZONE_GROUP_TOPOLOGY).controlUrl(),
                SonosActions.getZoneGroupState()).getOrDefault("ZoneGroupState", "");
        try {
            ZoneGroupState parsed = ZoneGroupState.parse(xml, SonosEndpoints.isLoopback(device.host()));
            if (addressTaken(parsed)) {
                topologyReadAt = Instant.EPOCH; // when a command found out, the poll after it does too
                throw new IOException("another speaker has this address now");
            }
            topology = parsed;
            topologyReadAt = clock.instant();
            return parsed;
        } catch (IllegalArgumentException _) {
            throw new SoapFault(0, "Unreadable zone group state");
        }
    }

    /**
     * Any player answers for its whole household, so an answer alone does not say that this room gave it. When the
     * household has this room elsewhere and another speaker here, the router has dealt the addresses out anew, and what
     * is sent to the registered address reaches that one. A room the household does not list is taken to be here.
     */
    private boolean addressTaken(ZoneGroupState household) {
        return household.member(settings.uuid()).filter(self -> !self.host().equals(device.host())).isPresent()
                && household.hosts().contains(device.host());
    }

    /**
     * Runs a transport command on the coordinator. A room the last topology read put in another room's group is
     * looked up again first: ungrouped in the Sonos app since, it would command its old coordinator, which still takes
     * the command. Sonos answers 800 when the target is no longer the coordinator (grouped in the Sonos app since the
     * last read): re-read once and retry.
     */
    private void onCoordinator(Consumer<ServiceEndpoint> command) {
        if (otherCoordinator().isPresent()) {
            commands.run(LOOK_UP_GROUPS, this::readTopology);
        }
        try {
            command.accept(coordinatorAvTransport());
        } catch (RendererFaultException fault) {
            if (fault.errorCode() != NOT_COORDINATOR) {
                throw fault;
            }
            commands.run(LOOK_UP_GROUPS, this::readTopology);
            command.accept(coordinatorAvTransport());
        }
    }

    /** Transport commands must reach the group coordinator; a standalone room coordinates itself. */
    private ServiceEndpoint coordinatorAvTransport() {
        Optional<ZoneGroupState.Member> coordinator = otherCoordinator();
        if (coordinator.isPresent()) {
            return endpoint(coordinator.get().host(), coordinator.get().port(), AV_TRANSPORT_PATH, AV_TRANSPORT);
        }
        return own(AV_TRANSPORT_PATH, AV_TRANSPORT);
    }

    /** The coordinator of this room's group, when the last topology read named another room. */
    private Optional<ZoneGroupState.Member> otherCoordinator() {
        ZoneGroupState current = topology;
        if (current == null) {
            return Optional.empty();
        }
        return current.groupOf(settings.uuid())
                .flatMap(ZoneGroupState.Group::coordinatorMember)
                .filter(member -> !member.uuid().equals(settings.uuid()));
    }

    private ServiceEndpoint renderingControl() {
        return own(SonosEndpoints.RENDERING_CONTROL_PATH, SonosEndpoints.RENDERING_CONTROL);
    }

    private ServiceEndpoint own(String path, String serviceType) {
        return endpoint(device.host(), settings.port(), path, serviceType);
    }

    /** A speaker at an address no URL can carry is one Home Control cannot reach, not an error of its own. */
    private ServiceEndpoint endpoint(String host, int port, String path, String serviceType) {
        try {
            return SonosEndpoints.endpoint(host, port, path, serviceType);
        } catch (MalformedURLException e) {
            throw new DeviceOfflineException(device.name() + " could not be reached: " + e.getMessage(), e);
        }
    }

    private UnsupportedActionException unsupported(String what) {
        return new UnsupportedActionException(device.name() + " is a Sonos speaker and " + what);
    }

    @Override
    public void close() {
        closed = true;
        live = false;
        publisher.close();
        poller.close();
        onClosed.run();
    }

    /** Every callback runs on the poll loop's thread. */
    private final class Link implements ReconnectingPoller.Link {

        /** A grouped room shows its coordinator's track, and its own volume. */
        private void readState() throws IOException, SoapFault {
            renderer.read(new RendererStatePoller.Endpoints(coordinatorAvTransport(), renderingControl(), 100, true));
        }

        @Override
        public void connect() throws IOException {
            try {
                readTopology();
                sink = readSink();
                readState();
            } catch (SoapFault fault) {
                throw new IOException(device.id() + " refused to report its state: " + fault.getMessage());
            }
            live = true;
            unreachable.connected();
        }

        /** A speaker that will not say what it plays is still worth driving; it gets the default formats. */
        private ProtocolInfo readSink() throws IOException {
            try {
                return commands.sink(own(SonosEndpoints.CONNECTION_MANAGER_PATH, SonosEndpoints.CONNECTION_MANAGER));
            } catch (SoapFault _) {
                return ProtocolInfo.UNKNOWN;
            }
        }

        @Override
        public void poll() throws IOException {
            if (Duration.between(topologyReadAt, clock.instant()).compareTo(timings.topologyInterval()) >= 0) {
                try {
                    readTopology();
                } catch (SoapFault fault) {
                    log.debug("{}: topology unavailable: {}", device.id(), fault.getMessage());
                }
            }
            try {
                readState();
            } catch (SoapFault fault) {
                log.debug("{}: poll failed: {}", device.id(), fault.getMessage());
            }
        }

        @Override
        public Duration nextPollDelay() {
            return renderer.nextPollDelay();
        }

        @Override
        public void disconnected(Exception cause) {
            live = false;
            unreachable.failed(cause);
            renderer.lost();
        }
    }
}
