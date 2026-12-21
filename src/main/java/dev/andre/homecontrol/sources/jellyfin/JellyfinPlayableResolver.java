package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.PlayableResolver;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Jellyfin item → native Android TV app, Jellyfin's web client on a device that declares
 * {@link Capability#JELLYFIN_WEB} (a reference that asks Jellyfin nothing: the executor finds out whether its
 * session is open), open session, or receiver message/direct stream. A TV series takes the same routes as the episode
 * it plays now ({@link JellyfinEpisodes}).
 */
public class JellyfinPlayableResolver implements PlayableResolver {

    private final JellyfinSetupService setup;
    private final JellyfinSessions sessions;
    private final JellyfinClient client;
    private final JellyfinStreams streams;
    private final JellyfinEpisodes episodes;

    public JellyfinPlayableResolver(JellyfinSetupService setup, JellyfinSessions sessions, JellyfinClient client,
                                    JellyfinStreams streams) {
        this.setup = setup;
        this.sessions = sessions;
        this.client = client;
        this.streams = streams;
        this.episodes = new JellyfinEpisodes(client);
    }

    @Override
    public boolean resolves(PlayableRef ref) {
        return ref instanceof JellyfinPlayable.InLibrary;
    }

    @Override
    public Resolution resolve(PlayableRef ref, ContentItem item, Device device, Set<Capability> capabilities) {
        JellyfinPlayable.InLibrary wanted = (JellyfinPlayable.InLibrary) ref;
        Optional<JellyfinSettings> settings = setup.settings();
        Optional<JellyfinConnection> connection = setup.connection();
        if (settings.isEmpty() || connection.isEmpty()) {
            return Resolution.note(JellyfinException.NOT_CONNECTED);
        }
        if (wanted.serverId() != null && !wanted.serverId().isBlank()
                && !wanted.serverId().equalsIgnoreCase(settings.get().serverId())) {
            return Resolution.note("this item is from a different Jellyfin server");
        }
        return switch (wanted) {
            case JellyfinPlayable.Item single ->
                    resolveItem(single, settings.get(), connection.get(), device, capabilities);
            case JellyfinPlayable.Series series ->
                    resolveSeries(series, settings.get(), connection.get(), device, capabilities);
        };
    }

    /** The series' episode, resolved as if it had been asked for itself. */
    private Resolution resolveSeries(JellyfinPlayable.Series series, JellyfinSettings settings,
                                     JellyfinConnection connection, Device device, Set<Capability> capabilities) {
        Optional<JsonNode> episode;
        try {
            episode = episodes.next(connection, series.seriesId());
        } catch (JellyfinException | IllegalArgumentException e) {
            return Resolution.note("could not ask Jellyfin for the next episode (" + e.getMessage() + ")");
        }
        if (episode.isEmpty()) {
            return Resolution.note("Jellyfin has no episode of this series to play");
        }
        JellyfinPlayable.Item resuming = JellyfinItemMapper.reference(episode.get());
        Resolution resolution = resolveItem(series.resumes() ? resuming : resuming.fromStart(), settings, connection,
                device, capabilities);
        return new Resolution(resolution.playables(), resolution.liveCapabilities(), resolution.notes(),
                JellyfinItemMapper.toItem(episode.get()).orElse(null));
    }

    private Resolution resolveItem(JellyfinPlayable.Item wanted, JellyfinSettings settings, JellyfinConnection connection,
                                   Device device, Set<Capability> capabilities) {
        boolean nativeApp = capabilities.containsAll(Set.of(Capability.ANDROID_APPS, Capability.APP_LINK,
                Capability.REMOTE_KEYS));
        boolean web = !nativeApp && capabilities.containsAll(Set.of(Capability.JELLYFIN_WEB, Capability.APP_LINK,
                Capability.REMOTE_KEYS)) && JellyfinDeviceAccess.tellsDevices(settings);
        List<PlayableRef> playables = new ArrayList<>();
        Set<Capability> liveCapabilities = nativeApp || web ? Set.of(Capability.JELLYFIN_CLIENT) : Set.of();
        List<String> notes = new ArrayList<>();
        if (nativeApp) {
            playables.add(nativeStart(wanted, settings, device));
        } else if (web) {
            playables.add(new JellyfinPlayable.Web(wanted.itemId(), wanted.resumeTicks()));
        } else {
            Optional<Resolution> session = openSession(wanted, device, notes);
            if (session.isPresent()) {
                return session.get();
            }
        }
        addReceiverPlayable(wanted, settings, connection, device, capabilities, playables, notes);
        return new Resolution(playables, liveCapabilities, notes);
    }

    /** Preview remains read-only; native startup wins but Cast remains an explicit retry. */
    private static PlayableRef nativeStart(JellyfinPlayable.Item wanted, JellyfinSettings settings, Device device) {
        if (settings.player(device.id()) == JellyfinSettings.Player.VLC) {
            return new JellyfinPlayable.Vlc(wanted.itemId());
        }
        return new JellyfinPlayable.App(wanted.itemId(), wanted.resumeTicks());
    }

    /** The whole resolution when a controllable Jellyfin app is open on the device; otherwise a note why not. */
    private Optional<Resolution> openSession(JellyfinPlayable.Item wanted, Device device, List<String> notes) {
        try {
            Optional<JellyfinSession> open = sessions.sessionFor(device);
            if (open.isEmpty()) {
                notes.add("no Jellyfin app is open on " + device.name());
            }
            return open.map(session -> new Resolution(List.of(new JellyfinPlayable.Session(session.id(),
                    wanted.itemId(), wanted.resumeTicks(), session.client())), Set.of(Capability.JELLYFIN_CLIENT), List.of()));
        } catch (JellyfinException e) {
            notes.add("could not ask Jellyfin which apps are open (" + e.getMessage() + ")");
            return Optional.empty();
        }
    }

    /** The receiver message on a Cast device, or else a direct stream on a media renderer or local audio sink. */
    private void addReceiverPlayable(JellyfinPlayable.Item wanted, JellyfinSettings settings, JellyfinConnection connection,
                                     Device device, Set<Capability> capabilities, List<PlayableRef> playables,
                                     List<String> notes) {
        boolean cast = capabilities.contains(Capability.CAST_RECEIVER);
        boolean renderer = capabilities.contains(Capability.MEDIA_RENDERER);
        boolean local = capabilities.contains(Capability.LOCAL_AUDIO_SINK);
        if (!cast && !renderer && !local) {
            return;
        }
        JsonNode fetched;
        try {
            fetched = client.get(connection, "/Items/" + JellyfinClient.id(wanted.itemId()),
                    Map.of("userId", connection.userId()));
        } catch (JellyfinException | IllegalArgumentException e) {
            notes.add("could not load the item from Jellyfin (" + e.getMessage() + ")");
            return;
        }
        if (cast) {
            playables.add(JellyfinCastMessages.playable(settings, connection.token(), fetched,
                    wanted.resumeTicks(), device.name()));
            return;
        }
        // The direct stream is unreachable on a Cast device (the receiver message always wins in the
        // planner), so it is only worth asking Jellyfin for one on a plain media renderer or a local
        // audio sink (spec §5.3, groundwork for Wi-Fi speakers and Bluetooth speakers, sub-projects I/J).
        // The server's own player fetches the stream for a local sink; TVs and speakers need the device-facing address.
        URI streamBase = renderer ? settings.deviceServerUrl() : settings.serverUrl();
        try {
            streams.directStream(connection, streamBase, fetched).ifPresentOrElse(playables::add,
                    () -> notes.add("Jellyfin reports no format this device can play directly"));
        } catch (JellyfinException e) {
            notes.add("could not ask Jellyfin how to stream the item (" + e.getMessage() + ")");
        }
    }
}
