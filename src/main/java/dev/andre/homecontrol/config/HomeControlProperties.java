package dev.andre.homecontrol.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.boot.context.properties.bind.Name;

import java.nio.file.Path;

/**
 * {@code home-control.*}: where the application keeps its files, and whether it looks for devices with mDNS, and on
 * which interface.
 */
@ConfigurationProperties("home-control")
public record HomeControlProperties(@DefaultValue("./data") Path dataDir, @DefaultValue Discovery discovery) {

    /**
     * {@code home-control.discovery.*}; SSDP keeps its own {@code home-control.ssdp.*}.
     *
     * @param networkInterface {@code home-control.discovery.interface} ({@code interface} is a Java keyword): an
     *                         interface name or an address of this host, or blank for the one the host routes
     *                         multicast through
     */
    public record Discovery(@DefaultValue("true") boolean enabled, @Name("interface") String networkInterface) {

        public Discovery {
            networkInterface = networkInterface == null ? "" : networkInterface.strip();
        }
    }
}
