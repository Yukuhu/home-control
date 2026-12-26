package dev.andre.homecontrol.adapters.sonos.protocol;

import dev.andre.homecontrol.adapters.upnp.protocol.UpnpXml;
import org.w3c.dom.Element;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * A Sonos household's groups, from ZoneGroupTopology#GetZoneGroupState (both firmware shapes). The
 * document is device-supplied, so only members at a plain-http, private IP literal location are kept.
 *
 * @param hosts where the household has any speaker, also a surround or a sub, which is no member of a group
 */
public record ZoneGroupState(List<Group> groups, Set<String> hosts) {

    public record Member(String uuid, URI location, String zoneName, boolean invisible) {
        public String host() {
            return location.getHost();
        }

        public int port() {
            return location.getPort() > 0 ? location.getPort() : SonosEndpoints.DEFAULT_PORT;
        }
    }

    public record Group(String coordinator, String id, List<Member> members) {
        public Group {
            members = List.copyOf(members);
        }

        public boolean contains(String uuid) {
            return members.stream().anyMatch(member -> member.uuid().equals(uuid));
        }

        public Optional<Member> coordinatorMember() {
            return members.stream().filter(member -> member.uuid().equals(coordinator)).findFirst();
        }

        public List<Member> visibleMembers() {
            return members.stream().filter(member -> !member.invisible()).toList();
        }
    }

    public ZoneGroupState {
        groups = List.copyOf(groups);
        hosts = Set.copyOf(hosts);
    }

    /** Members at loopback locations are dropped; see {@link #parse(String, boolean)}. */
    public static ZoneGroupState parse(String xml) {
        return parse(xml, false);
    }

    /**
     * {@code allowLoopback} only when the player that answered is itself at a loopback address: a
     * LAN player naming 127.0.0.1 as a room would otherwise point this appliance at its own services.
     */
    public static ZoneGroupState parse(String xml, boolean allowLoopback) {
        Element root = UpnpXml.parse(xml);
        List<Group> groups = new ArrayList<>();
        Set<String> hosts = new HashSet<>();
        List<Element> groupElements = "ZoneGroup".equals(UpnpXml.localName(root)) ? List.of(root) : UpnpXml.descendants(root, "ZoneGroup");
        for (Element group : groupElements) {
            List<Member> members = new ArrayList<>();
            for (Element member : UpnpXml.childElements(group)) {
                parseMember(member, allowLoopback).ifPresent(members::add);
            }
            groups.add(new Group(group.getAttribute("Coordinator"), group.getAttribute("ID"), members));
            members.forEach(member -> hosts.add(member.host()));
            for (Element satellite : UpnpXml.descendants(group, "Satellite")) {
                location(satellite, allowLoopback).ifPresent(location -> hosts.add(location.getHost()));
            }
        }
        return new ZoneGroupState(groups, hosts);
    }

    private static Optional<Member> parseMember(Element member, boolean allowLoopback) {
        if (!"ZoneGroupMember".equals(UpnpXml.localName(member))) {
            return Optional.empty(); // Satellite elements are children of members, never of groups.
        }
        String uuid = member.getAttribute("UUID");
        if (uuid.isBlank()) {
            return Optional.empty();
        }
        return location(member, allowLoopback).map(location -> new Member(uuid, location,
                member.getAttribute("ZoneName"), "1".equals(member.getAttribute("Invisible"))));
    }

    /** Empty for a location outside the LAN or by host name: never call a device-supplied one. */
    private static Optional<URI> location(Element speaker, boolean allowLoopback) {
        try {
            return Optional.of(URI.create(speaker.getAttribute("Location")))
                    .filter(location -> SonosEndpoints.isLanLocation(location, allowLoopback));
        } catch (IllegalArgumentException _) {
            return Optional.empty();
        }
    }

    public Optional<Group> groupOf(String uuid) {
        return groups.stream().filter(group -> group.contains(uuid)).findFirst();
    }

    public Optional<Member> member(String uuid) {
        return groups.stream().flatMap(group -> group.members().stream()).filter(member -> member.uuid().equals(uuid)).findFirst();
    }

    public List<Member> visibleMembers() {
        return groups.stream().flatMap(group -> group.visibleMembers().stream()).toList();
    }
}
