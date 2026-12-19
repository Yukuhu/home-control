package dev.andre.homecontrol.sources.workflows;

/**
 * Published by {@link WorkflowStore} once a change of the saved workflows is kept: {@code workflowId}'s, or any of them
 * when it is null. Their tiles and rails are dropped and loaded once afresh
 * ({@link WorkflowConfiguration.ContentChanges}), not refreshed as a {@code ContentChangedEvent}'s are: a tile from
 * before the change may name a revision that is gone.
 */
public record WorkflowChangedEvent(String workflowId) {

    /** Any workflow may have changed. */
    public WorkflowChangedEvent() {
        this(null);
    }
}
