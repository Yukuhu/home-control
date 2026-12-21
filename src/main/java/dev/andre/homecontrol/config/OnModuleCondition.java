package dev.andre.homecontrol.config;

import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Locale;

/**
 * A module is on when {@code home-control.<segment>.enabled} says so, or is unset and the module is on by default, and
 * its parent is on too. The setting takes the words Spring reads as a boolean, in any case, so that the module's own
 * {@code enabled} property never disagrees with this rule. Anything else, an empty value included, stops the start
 * through Spring Boot's failure analysis, which names the setting, the value and where it was set.
 */
public class OnModuleCondition extends SpringBootCondition {

    /** Whether {@code module} is on by this rule, for code that must agree with {@link ConditionalOnModule}. */
    public static boolean isOn(Environment environment, Module module) {
        for (Module each = module; each != null; each = each.parent().orElse(null)) {
            if (!switchedOn(environment, each)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Module module = metadata.getAnnotations().get(ConditionalOnModule.class).getEnum("value", Module.class);
        for (Module each = module; each != null; each = each.parent().orElse(null)) {
            if (!switchedOn(context.getEnvironment(), each)) {
                return ConditionOutcome.noMatch("module " + each.segment() + " is off (" + each.property() + ")");
            }
        }
        return ConditionOutcome.match("module " + module.segment() + " is on");
    }

    /** What {@code module}'s own switch says, leaving its parent aside. */
    static boolean switchedOn(Environment environment, Module module) {
        String value = environment.getProperty(module.property());
        if (value == null) {
            return module.enabledByDefault();
        }
        return switch (value.strip().toLowerCase(Locale.ROOT)) {
            case "true", "on", "yes", "1" -> true;
            case "false", "off", "no", "0" -> false;
            default -> throw new InvalidConfigurationPropertyValueException(module.property(), value,
                    "true, on, yes or 1 switches the module on, and false, off, no or 0 switches it off;"
                            + " leave the setting out to keep the module " + (module.enabledByDefault() ? "on" : "off")
                            + ", its default");
        };
    }
}
