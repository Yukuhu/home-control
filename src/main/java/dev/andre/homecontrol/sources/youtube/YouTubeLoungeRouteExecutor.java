package dev.andre.homecontrol.sources.youtube;

import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.CastAppQuery;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.playback.DelegatedRoute;
import dev.andre.homecontrol.core.playback.RouteExecutor;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Plays a {@link YouTubeLoungeRoute}: asks the YouTube receiver on the Cast device for its screen id,
 * then starts the video through the unofficial Lounge API. Best effort; every failure names the step.
 * Offline and unsupported devices pass through unchanged so the play sheet can say so.
 */
public class YouTubeLoungeRouteExecutor implements RouteExecutor {

    public static final String RECEIVER_APP_ID = "233637DE";
    public static final String MDX_NAMESPACE = "urn:x-cast:com.google.youtube.mdx";
    private static final CastAppQuery SESSION_STATUS = new CastAppQuery(RECEIVER_APP_ID, MDX_NAMESPACE,
            Map.of("type", "getMdxSessionStatus"), "mdxSessionStatus");

    private final DeviceCommands commands;
    private final LoungeClient lounge;
    private final YouTubeSetupService setup;

    public YouTubeLoungeRouteExecutor(DeviceCommands commands, LoungeClient lounge, YouTubeSetupService setup) {
        this.commands = commands;
        this.lounge = lounge;
        this.setup = setup;
    }

    @Override
    public Set<String> keys() {
        return Set.of(YouTubeLoungeRoute.ROUTE_KEY);
    }

    @Override
    public void execute(DelegatedRoute route, Device device) {
        if (!(route instanceof YouTubeLoungeRoute(var videoId))) {
            throw new IllegalArgumentException("Not a YouTube Lounge route");
        }
        Map<String, Object> reply;
        try {
            reply = commands.query(device.id(), SESSION_STATUS);
        } catch (ActionFailedException e) {
            throw failed(device, "the YouTube receiver did not answer (" + e.getMessage() + ")", e);
        }
        if (!(reply.get("data") instanceof Map<?, ?> data) || !(data.get("screenId") instanceof String screenId)
                || screenId.isBlank()) {
            throw failed(device, "the YouTube receiver did not report a screen id", null);
        }
        try {
            String token = lounge.loungeToken(screenId);
            LoungeClient.LoungeSession session = lounge.bind(token, remoteId());
            lounge.setPlaylist(token, session, videoId);
        } catch (LoungeException e) {
            throw failed(device, e.getMessage(), e);
        }
    }

    /**
     * One id per server, so the TV lists Home Control as one remote however often it plays. The first play saves it
     * through {@link YouTubeSetupService#update}, so an id another play saved meanwhile is the one used, and a YouTube
     * Cast switch changed meanwhile is kept.
     */
    private String remoteId() {
        YouTubeSettings settings = setup.settings();
        if (hasRemoteId(settings)) {
            return settings.loungeRemoteId();
        }
        String created = UUID.randomUUID().toString();
        return setup.update(current -> hasRemoteId(current) ? current : current.withLoungeRemoteId(created))
                .loungeRemoteId();
    }

    private static boolean hasRemoteId(YouTubeSettings settings) {
        return settings.loungeRemoteId() != null && !settings.loungeRemoteId().isBlank();
    }

    /** {@code cause} is null when the receiver's own answer is the reason. */
    private static ActionFailedException failed(Device device, String reason, Throwable cause) {
        return new ActionFailedException(device.name() + ": YouTube Cast (best effort, unofficial API) failed: " + reason
                + ". Use the YouTube app route, or switch YouTube Cast off for this device in Setup.", cause);
    }
}
