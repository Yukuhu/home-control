package dev.andre.homecontrol.web;

import dev.andre.homecontrol.content.RailSnapshot;
import dev.andre.homecontrol.content.RailStatus;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.NowPlaying;
import dev.andre.homecontrol.core.PlaybackState;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class EventStreamControllerTest extends WebSliceTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void aNewSubscriberGetsOneStateEventPerDevice() throws Exception {
        Map<String, DeviceState> states = new LinkedHashMap<>();
        states.put("living", new DeviceState(DeviceStatus.CONNECTED, true, "com.netflix.ninja", 12, 100, false, Instant.EPOCH));
        states.put("bedroom", DeviceState.unpaired());
        given(devices.states()).willReturn(states);
        sendsTheSnapshotAtOnce();
        given(rails.peek()).willReturn(List.of());

        MvcResult result = mockMvc.perform(get("/events").accept("text/event-stream"))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body).contains("event:state");
        assertThat(body.indexOf("\"deviceId\":\"living\"")).isLessThan(body.indexOf("\"deviceId\":\"bedroom\""));
        assertThat(body).contains("\"currentApp\":\"com.netflix.ninja\"").contains("\"status\":\"UNPAIRED\"");
    }

    /**
     * The labels come next to the state itself: a page that was open during an upgrade reconnects with the script it
     * loaded before, which reads the state's own fields.
     */
    @Test
    void aStateEventCarriesTheLabelsNextToTheState() throws Exception {
        given(devices.states()).willReturn(Map.of("living", new DeviceState(DeviceStatus.CONNECTED, true,
                "com.netflix.ninja", 7, 15, false, Instant.EPOCH,
                new NowPlaying("Severance", PlaybackState.PLAYING, 65.0, 3420.0))));
        sendsTheSnapshotAtOnce();
        given(rails.peek()).willReturn(List.of());

        String body = mockMvc.perform(get("/events").accept("text/event-stream"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(body).contains("""
                {"deviceId":"living","state":{"status":"CONNECTED","powerOn":true,"currentApp":"com.netflix.ninja",\
                "volumeLevel":7,"volumeMax":15,"muted":false,"updatedAt":"1970-01-01T00:00:00Z",\
                "nowPlaying":{"title":"Severance","state":"PLAYING","positionSeconds":65.0,"durationSeconds":3420.0},\
                "statusHint":null,"statusLabel":"Connected","appLabel":"Netflix","volumePercent":47,"volumeLabel":"vol 47%"}}""");
    }

    @Test
    void aNewSubscriberAlsoGetsOneRailSummaryPerCachedRail() throws Exception {
        Map<String, DeviceState> states = new LinkedHashMap<>();
        states.put("living", DeviceState.unpaired());
        given(devices.states()).willReturn(states);
        sendsTheSnapshotAtOnce();
        RailDescriptor descriptor = new RailDescriptor("jellyfin", "a", "Rail A");
        ContentItem item = new ContentItem("item-1", "jellyfin", ContentKind.MOVIE, "Big Buck Bunny", null, null, List.of());
        RailSnapshot snapshot = new RailSnapshot(descriptor, RailStatus.READY,
                List.of(item), Instant.EPOCH, null, false, 1);
        given(rails.peek()).willReturn(List.of(snapshot));

        MvcResult result = mockMvc.perform(get("/events").accept("text/event-stream"))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body.indexOf("event:state")).isLessThan(body.indexOf("event:rail"));
        // A tab that missed a rail appearing or going while it was away learns of it from the list.
        assertThat(body).contains("\"railId\":\"a\"").doesNotContain("Big Buck Bunny")
                .contains("event:rails").contains("{\"rails\":[\"jellyfin/a\"]}");
    }

    @Test
    void theStreamAsksAProxyNeitherToBufferNorToCacheIt() throws Exception {
        given(devices.states()).willReturn(Map.of());
        sendsTheSnapshotAtOnce();
        given(rails.peek()).willReturn(List.of());

        mockMvc.perform(get("/events").accept("text/event-stream"))
                .andExpect(status().isOk())
                .andExpect(request().asyncStarted())
                .andExpect(header().string("X-Accel-Buffering", "no"))
                .andExpect(header().string("Cache-Control", "no-cache"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));
    }

    /** The stream sends a new tab's snapshot from that tab's own queue; here it runs at once, as on an idle stream. */
    private void sendsTheSnapshotAtOnce() {
        given(broadcaster.subscribe(any(), any())).willAnswer(call -> {
            SseEmitter emitter = new SseEmitter(0L);
            call.<EventStream.Send>getArgument(1).to(emitter);
            return emitter;
        });
    }
}
