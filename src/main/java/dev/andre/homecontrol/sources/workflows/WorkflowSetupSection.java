package dev.andre.homecontrol.sources.workflows;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.config.SetupSection;
import dev.andre.homecontrol.security.LoginService;
import java.net.URI;
import org.springframework.beans.factory.ObjectProvider;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnModule(Module.WORKFLOWS)
public final class WorkflowSetupSection extends SetupSection {
    public record Summary(String id, String name, WorkflowDraft.Mode mode, boolean enabled, long revision) {}
    /** @param token what removes the definition, or null when this release must not remove it */
    public record Problem(String token, String message) {}
    public record View(List<Summary> definitions, List<Problem> problems, boolean needsLoginPassword) {}
    private static final String NEWER = "This workflow was written by a newer Home Control. It is kept as it is;"
            + " upgrade Home Control to use it again. Until then the login password cannot be removed.";
    private final ObjectProvider<WorkflowStore> store;
    private final ObjectProvider<LoginService> login;
    public WorkflowSetupSection(ObjectProvider<WorkflowStore> store, ObjectProvider<LoginService> login) {
        super("workflows", "Workflows", Group.CONTENT_SOURCES, 50);
        this.store = store; this.login = login;
    }

    @Override
    public View view(URI baseUrl) {
        var storage = store.getIfAvailable();
        var authentication = login.getIfAvailable();
        List<Problem> problems = new ArrayList<>();
        if (storage != null) {
            storage.problems().keySet().stream().sorted()
                    .map(id -> new Problem(WorkflowRecoveryToken.encode(id), "Stored definition cannot be loaded"))
                    .forEach(problems::add);
            storage.fromNewerVersion().forEach(_ -> problems.add(new Problem(null, NEWER)));
        }
        return new View(storage == null ? List.of() : storage.all().stream()
                .map(d -> new Summary(d.id(), d.draft().name(), d.draft().mode(), d.draft().enabled(), d.revision())).toList(),
                problems, authentication == null || !authentication.loginRequired());
    }
}
