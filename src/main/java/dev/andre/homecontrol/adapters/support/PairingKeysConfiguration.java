package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.StoredPairingKeys;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The pairing keys' bookkeeping, whatever modules are on, so no key outlives its device or stays in plain text. */
@Configuration(proxyBeanMethods = false)
public class PairingKeysConfiguration {

    @Bean
    public StoredPairingKeys storedPairingKeys(DeviceSecrets secrets) {
        return new PromptPairingKeys(secrets);
    }
}
