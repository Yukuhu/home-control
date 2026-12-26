package dev.andre.homecontrol.adapters.sonos;

import dev.andre.homecontrol.adapters.upnp.protocol.UpnpXml;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** Several fake players sharing one topology. Bind players to distinct loopback addresses (127.0.0.2, …). */
public class FakeSonosHousehold implements AutoCloseable {

    public static final String HOUSEHOLD = "Sonos_7yHxP2wqKbL1aZ3mN5cD9eF0gH";

    private final List<FakeSonosPlayer> players = new CopyOnWriteArrayList<>();
    /** member uuid → coordinator uuid */
    private final Map<String, String> coordinatorOf = new ConcurrentHashMap<>();
    /** member uuid → the player that answers at its address, where that is another one's */
    private final Map<String, FakeSonosPlayer> traded = new ConcurrentHashMap<>();
    /** surround speaker → the uuid of the room it belongs to; the topology lists it inside that room's speaker */
    private final Map<FakeSonosPlayer, String> surrounds = new ConcurrentHashMap<>();
    /** Rooms the topology lists besides the players, each a group of its own at a LAN address no fake serves. */
    private volatile int extraRooms;

    public FakeSonosPlayer addPlayer(String bindAddress, String uuid, String zoneName) throws IOException {
        FakeSonosPlayer player = new FakeSonosPlayer(this, bindAddress, uuid, zoneName);
        players.add(player);
        coordinatorOf.put(uuid, uuid);
        return player;
    }

    /** A surround speaker of {@code room}, which is no room of its own. */
    public FakeSonosPlayer addSurround(String bindAddress, String uuid, FakeSonosPlayer room) throws IOException {
        FakeSonosPlayer surround = new FakeSonosPlayer(this, bindAddress, uuid, room.zoneName());
        surrounds.put(surround, room.uuid());
        return surround;
    }

    public synchronized void removePlayer(FakeSonosPlayer player) {
        leave(player.uuid());
        players.remove(player);
        coordinatorOf.remove(player.uuid());
        player.close();
    }

    public synchronized void join(String member, String coordinator) {
        coordinatorOf.put(member, coordinatorOf(coordinator));
    }

    /** The leaving player stands alone; if it coordinated others, the first of them takes over. */
    public synchronized void leave(String member) {
        List<String> followers = coordinatorOf.entrySet().stream()
                .filter(entry -> entry.getValue().equals(member) && !entry.getKey().equals(member))
                .map(Map.Entry::getKey).sorted().toList();
        coordinatorOf.put(member, member);
        followers.forEach(follower -> coordinatorOf.put(follower, followers.getFirst()));
    }

    /** The two speakers have each other's address now, as after a router dealt them out anew: each answers as the other. */
    public synchronized void tradeAddresses(FakeSonosPlayer one, FakeSonosPlayer other) {
        traded.put(one.uuid(), other);
        traded.put(other.uuid(), one);
    }

    /** Every speaker is at its own address again. */
    public synchronized void returnAddresses() {
        traded.clear();
    }

    public String coordinatorOf(String uuid) {
        return coordinatorOf.getOrDefault(uuid, uuid);
    }

    public boolean isCoordinator(String uuid) {
        return coordinatorOf(uuid).equals(uuid);
    }

    /** Makes the topology list {@code rooms} more rooms than there are players, as a forged answer could. */
    public void listAlso(int rooms) {
        extraRooms = rooms;
    }

    public synchronized String zoneGroupState() {
        StringBuilder xml = new StringBuilder("<ZoneGroupState><ZoneGroups>");
        for (FakeSonosPlayer coordinator : players) {
            if (!isCoordinator(coordinator.uuid())) {
                continue;
            }
            xml.append("<ZoneGroup Coordinator=\"").append(coordinator.uuid()).append("\" ID=\"")
                    .append(coordinator.uuid()).append(":1\">");
            for (FakeSonosPlayer member : players) {
                if (coordinatorOf(member.uuid()).equals(coordinator.uuid())) {
                    xml.append("<ZoneGroupMember").append(attributes(member)).append('>');
                    surrounds.forEach((surround, room) -> {
                        if (room.equals(member.uuid())) {
                            xml.append("<Satellite").append(attributes(surround)).append(" Invisible=\"1\"/>");
                        }
                    });
                    xml.append("</ZoneGroupMember>");
                }
            }
            xml.append("</ZoneGroup>");
        }
        for (int room = 0; room < extraRooms; room++) {
            String uuid = "RINCON_EXTRA" + room;
            xml.append("<ZoneGroup Coordinator=\"").append(uuid).append("\" ID=\"").append(uuid)
                    .append(":1\"><ZoneGroupMember UUID=\"").append(uuid).append("\" Location=\"http://192.168.1.")
                    .append(room % 250 + 2).append(":1400/xml/device_description.xml\" ZoneName=\"Room ").append(room)
                    .append("\"/></ZoneGroup>");
        }
        return xml.append("</ZoneGroups><VanishedDevices></VanishedDevices></ZoneGroupState>").toString();
    }

    private String attributes(FakeSonosPlayer speaker) {
        return " UUID=\"" + speaker.uuid() + "\" Location=\"" + traded.getOrDefault(speaker.uuid(), speaker).location()
                + "\" ZoneName=\"" + UpnpXml.escape(speaker.zoneName()) + "\" SoftwareVersion=\"85.0-65020\" BootSeq=\"98\"";
    }

    @Override
    public void close() {
        players.forEach(FakeSonosPlayer::close);
        surrounds.keySet().forEach(FakeSonosPlayer::close);
    }
}
