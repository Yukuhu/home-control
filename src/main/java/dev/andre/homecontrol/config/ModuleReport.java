package dev.andre.homecontrol.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Says once, when the application has started, which modules are on and why: a switch that never reached the
 * application, such as a misspelt variable in a Compose file, shows as the module's default.
 */
@Component
public class ModuleReport {

    private static final Logger log = LoggerFactory.getLogger(ModuleReport.class);

    private final Environment environment;

    public ModuleReport(Environment environment) {
        this.environment = environment;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void logModules() {
        if (log.isInfoEnabled()) {
            log.info("Modules: {}", describe(environment));
        }
    }

    /** The modules that are on, by the names their settings use. */
    public static List<String> on(Environment environment) {
        return Arrays.stream(Module.values()).filter(module -> OnModuleCondition.isOn(environment, module))
                .map(Module::segment).toList();
    }

    /** For example {@code cast on (default), jellyfin off (home-control.jellyfin.enabled=no)}, for every module. */
    static String describe(Environment environment) {
        return Arrays.stream(Module.values())
                .map(module -> module.segment() + (OnModuleCondition.isOn(environment, module) ? " on (" : " off (")
                        + reason(environment, module) + ")")
                .collect(Collectors.joining(", "));
    }

    private static String reason(Environment environment, Module module) {
        boolean switchedOn = OnModuleCondition.switchedOn(environment, module);
        Optional<Module> parentOff = module.parent().filter(parent -> !OnModuleCondition.isOn(environment, parent));
        if (switchedOn && parentOff.isPresent()) {
            return parentOff.get().segment() + " is off";
        }
        // The packaged application.yaml sets every switch to its default: a value that equals it says nothing more.
        return switchedOn == module.enabledByDefault() ? "default"
                : module.property() + "=" + environment.getProperty(module.property());
    }
}
