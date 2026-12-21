package dev.andre.homecontrol.sources.workflows;

import dev.andre.homecontrol.content.RailPreferences;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.playback.CastLoads;
import dev.andre.homecontrol.core.playback.DelegatedRoute;
import dev.andre.homecontrol.core.playback.PlayableRef;
import dev.andre.homecontrol.core.playback.RouteExecutor;
import java.util.Set;

/** Resolves fresh credentials only on Play, then serializes final dispatch with definition mutations. */
public final class WorkflowCastRouteExecutor implements RouteExecutor {
    private final WorkflowStore store;
    private final WorkflowRunner runner;
    private final DeviceQueries devices;
    private final DeviceCommands commands;
    private final RailPreferences preferences;

    public WorkflowCastRouteExecutor(WorkflowStore store, WorkflowRunner runner, DeviceQueries devices,
                                     DeviceCommands commands, RailPreferences preferences) {
        this.store = store;
        this.runner = runner;
        this.devices = devices;
        this.commands = commands;
        this.preferences = preferences;
    }

    @Override public Set<String> keys() {
        return Set.of(WorkflowCastRoute.ROUTE_KEY);
    }

    @Override public void execute(DelegatedRoute route, Device device) {
        if (!(route instanceof WorkflowCastRoute(var workflowId, var revision, var entryKey))) throw new IllegalArgumentException("Not a workflow route");
        try {
            requireSource();
            requireCast(device);
            var definition = store.find(workflowId)
                    .filter(d -> d.draft().enabled() && d.revision() == revision)
                    .orElseThrow(() -> new WorkflowException(WorkflowException.Stage.WORKFLOW,
                            "Workflow changed; reopen this item"));
            // resolve owns media-address validation; no fetch or DNS work happens under the store lock.
            var resolved = runner.resolve(definition, entryKey);
            var stream = new PlayableRef.StreamUrl(resolved.url(), resolved.mimeType());
            var action = new Action.CastLoad(CastLoads.DEFAULT_MEDIA_RECEIVER,
                    CastLoads.defaultMediaReceiver(stream, resolved.title()));
            store.ifCurrent(workflowId, revision, () -> {
                requireSource();
                requireCast(device);
                try {
                    commands.execute(device.id(), action);
                } catch (ActionFailedException refused) {
                    // A receiver can echo the secret media URL in its error reason: only the cause keeps its words.
                    throw new ActionFailedException("Workflow: Cast receiver could not start playback", refused);
                }
            });
        } catch (WorkflowException failure) {
            throw new ActionFailedException(failure.getMessage(), failure);
        }
    }

    private void requireSource() {
        if (!preferences.sourceEnabled(WorkflowContentSource.SOURCE_ID)) {
            throw new WorkflowException(WorkflowException.Stage.WORKFLOW, "source is disabled");
        }
    }

    private void requireCast(Device device) {
        if (!devices.capabilities(device.id()).contains(Capability.CAST_RECEIVER)) {
            throw new UnsupportedActionException("This device is not a Cast receiver");
        }
    }
}
