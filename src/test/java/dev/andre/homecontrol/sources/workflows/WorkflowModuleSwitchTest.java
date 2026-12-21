package dev.andre.homecontrol.sources.workflows;

import dev.andre.homecontrol.content.ContentProperties;
import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.content.RailPreferences;
import dev.andre.homecontrol.content.RailStatus;
import dev.andre.homecontrol.content.RailsChangedEvent;
import dev.andre.homecontrol.core.DeviceCommands;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.RefStrategy;
import dev.andre.homecontrol.core.playback.RouteStrategy;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.storage.SecretStore;
import dev.andre.homecontrol.testsupport.FakeLoginContext;
import dev.andre.homecontrol.testsupport.ModulesOffTest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.core.task.support.ExecutorServiceAdapter;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.mockito.Mockito;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowModuleSwitchTest {
    private final SecretStore secrets = mock(SecretStore.class);
    private final RailPreferences preferences = mock(RailPreferences.class);
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withBean(SecretStore.class, () -> secrets)
            .withBean(LoginService.class, () -> mock(LoginService.class))
            .withBean(DeviceQueries.class, () -> mock(DeviceQueries.class))
            .withBean(DeviceCommands.class, () -> mock(DeviceCommands.class))
            .withBean(RailPreferences.class, () -> preferences)
            .withUserConfiguration(WorkflowConfiguration.class, WorkflowSetupController.class, WorkflowSetupSection.class, WorkflowTestService.class);

    @Test void disabledModuleDoesNotReadDefinitionsOrCreateExecutionBeans() {
        context.withPropertyValues("home-control.workflows.enabled=false").run(app -> {
            assertThat(app).doesNotHaveBean(WorkflowStore.class).doesNotHaveBean(WorkflowContentSource.class)
                    .doesNotHaveBean(WorkflowRunner.class).doesNotHaveBean(WorkflowHttpClient.class)
                    .doesNotHaveBean(WorkflowCastRouteExecutor.class).doesNotHaveBean(WorkflowSetupController.class)
                    .doesNotHaveBean(WorkflowSetupSection.class).doesNotHaveBean(WorkflowTestService.class);
            verifyNoInteractions(secrets);
        });
    }

    @Test void defaultsEnableModuleWithoutLoopbackAndClientClosesWithContext() {
        var client = new AtomicReference<WorkflowHttpClient>();
        context.run(app -> {
            assertThat(app).hasSingleBean(WorkflowStore.class).hasSingleBean(WorkflowContentSource.class)
                    .hasSingleBean(WorkflowCastRouteExecutor.class);
            assertThat(app.getBean(WorkflowProperties.class).allowLoopback()).isFalse();
            assertThat(app.getBean(WorkflowContentSource.class).available()).isFalse();
            client.set(app.getBean(WorkflowHttpClient.class));
        });
        var closedClient = client.get();
        var fetch = new WorkflowHttpClient.Request("https://never.example", List.of());
        assertThatThrownBy(() -> closedClient.fetch(fetch))
                .isInstanceOf(WorkflowException.class).hasMessageContaining("closed");
    }

    @Test void aChangeOfEveryWorkflowDropsTheirTilesAndRailsAndAvoidsConstructionCycle() {
        var definition = new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, WorkflowIntegrationFixture.ID, 1,
                WorkflowFixtures.generated());
        when(secrets.names()).thenReturn(Set.of("workflow." + definition.id()));
        when(secrets.secret("workflow." + definition.id())).thenReturn(Optional.of(new WorkflowCodec().encode(definition)));
        when(preferences.sourceEnabled("workflows")).thenReturn(true);
        when(preferences.rails(any())).thenAnswer(call -> call.<List<ContentSource>>getArgument(0).stream()
                .flatMap(source -> source.rails().stream()).toList());
        when(preferences.refreshInterval(any())).thenReturn(Duration.ofMinutes(15));
        context.withUserConfiguration(CacheConfiguration.class).run(app -> {
            var catalogs = app.getBean(WorkflowCatalogs.class);
            var cache = app.getBean(RailCache.class);
            long generation = catalogs.begin(definition.id());
            String itemId = definition.id() + "." + "a".repeat(64);
            assertThat(catalogs.publish(definition, generation,
                    List.of(new WorkflowRunner.CatalogEntry("a".repeat(64), "Old", null, null)))).isTrue();
            cache.reconcile();
            long version = cache.peek().getFirst().version();

            app.publishEvent(new WorkflowChangedEvent());

            assertThat(catalogs.find(itemId)).isEmpty();
            assertThat(cache.peek()).singleElement().satisfies(row -> assertThat(row.version()).isGreaterThan(version));
            assertThat(catalogs.publish(definition, generation, List.of())).isFalse();
        });
    }

    @Test void aChangeToOneWorkflowKeepsTheOthersTilesAndRail() {
        var changed = new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, WorkflowIntegrationFixture.ID, 1,
                WorkflowFixtures.generated());
        var other = new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, "w-ba9876543210", 1,
                WorkflowFixtures.generated());
        when(secrets.names()).thenReturn(Set.of("workflow." + changed.id(), "workflow." + other.id()));
        when(secrets.secret("workflow." + changed.id())).thenReturn(Optional.of(new WorkflowCodec().encode(changed)));
        when(secrets.secret("workflow." + other.id())).thenReturn(Optional.of(new WorkflowCodec().encode(other)));
        when(preferences.sourceEnabled("workflows")).thenReturn(true);
        when(preferences.rails(any())).thenAnswer(call -> call.<List<ContentSource>>getArgument(0).stream()
                .flatMap(source -> source.rails().stream()).toList());
        when(preferences.refreshInterval(any())).thenReturn(Duration.ofMinutes(15));
        context.withUserConfiguration(CacheConfiguration.class).run(app -> {
            var catalogs = app.getBean(WorkflowCatalogs.class);
            var cache = app.getBean(RailCache.class);
            String changedItem = changed.id() + "." + "a".repeat(64);
            String otherItem = other.id() + "." + "b".repeat(64);
            assertThat(catalogs.publish(changed, catalogs.begin(changed.id()),
                    List.of(new WorkflowRunner.CatalogEntry("a".repeat(64), "Changed", null, null)))).isTrue();
            assertThat(catalogs.publish(other, catalogs.begin(other.id()),
                    List.of(new WorkflowRunner.CatalogEntry("b".repeat(64), "Other", null, null)))).isTrue();
            cache.reconcile();
            Map<String, Long> versions = new HashMap<>();
            cache.peek().forEach(row -> versions.put(row.railId(), row.version()));

            app.publishEvent(new WorkflowChangedEvent(changed.id()));

            assertThat(catalogs.find(changedItem)).isEmpty();
            assertThat(catalogs.find(otherItem)).isPresent();
            assertThat(cache.peek()).filteredOn(row -> row.railId().equals(other.id()))
                    .singleElement().extracting(row -> row.version()).isEqualTo(versions.get(other.id()));
            assertThat(cache.peek()).filteredOn(row -> row.railId().equals(changed.id()))
                    .singleElement().extracting(row -> row.version()).isNotEqualTo(versions.get(changed.id()));
        });
    }

    @Test void anEditedWorkflowsRailIsLoadedOnceThoughAReaderStartsItFirst() {
        var saved = new WorkflowDefinition(WorkflowDefinition.SCHEMA_VERSION, WorkflowIntegrationFixture.ID, 1,
                WorkflowFixtures.single(URI.create("https://api.example/feed")));
        when(secrets.names()).thenReturn(Set.of("workflow." + saved.id()));
        when(secrets.secret("workflow." + saved.id())).thenReturn(Optional.of(new WorkflowCodec().encode(saved)));
        when(preferences.sourceEnabled("workflows")).thenReturn(true);
        when(preferences.rails(any())).thenAnswer(call -> call.<List<ContentSource>>getArgument(0).stream()
                .flatMap(source -> source.rails().stream()).toList());
        when(preferences.refreshInterval(any())).thenReturn(Duration.ofMinutes(15));
        context.withUserConfiguration(ReadingCacheConfiguration.class).run(app -> {
            var cache = app.getBean(RailCache.class);
            var fetches = app.getBean(Fetches.class);
            ContentSource source = app.getBean(ContentSources.class).find("workflows").orElseThrow();
            cache.snapshots();
            fetches.runAll();
            clearInvocations(source);

            app.getBean(WorkflowStore.class).update(saved.id(), saved.revision(),
                    WorkflowFixtures.singleWith(List.of()), FakeLoginContext.loggedInBrowser());
            fetches.runAll();

            verify(source, times(1)).rail(saved.id());
            assertThat(cache.peek()).singleElement().satisfies(rail -> {
                assertThat(rail.status()).isEqualTo(RailStatus.READY);
                assertThat(rail.items()).extracting(ContentItem::title).containsExactly("Calls");
            });
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class CacheConfiguration {
        @Bean ContentSources sources(List<ContentSource> sources) { return new ContentSources(sources); }
        @Bean RailCache cache(ContentSources sources, RailPreferences preferences, ApplicationEventPublisher events) {
            // A shut-down executor lets the event reconcile metadata without starting any network requests.
            var executor = Executors.newVirtualThreadPerTaskExecutor();
            executor.shutdown();
            return new RailCache(sources, preferences, events, Clock.systemUTC(), cacheProperties(), executor);
        }
    }

    private static ContentProperties cacheProperties() {
        return new ContentProperties(
                new ContentProperties.Rails(false, Duration.ofSeconds(15), Duration.ofMinutes(1), 4, Map.of()),
                new ContentProperties.Search(Duration.ofSeconds(8)), "de-DE", "DE");
    }

    /** A rail cache whose loads wait for the test, with a reader of its rails, over sources whose loads are counted. */
    @Configuration(proxyBeanMethods = false)
    static class ReadingCacheConfiguration {
        @Bean ContentSources sources(List<ContentSource> sources) {
            return new ContentSources(sources.stream().map(Mockito::spy).toList());
        }
        @Bean Fetches fetches() { return new Fetches(); }
        // The loads run on the test's thread: there is no executor to shut down when the context closes.
        @Bean(destroyMethod = "")
        RailCache cache(ContentSources sources, RailPreferences preferences, ApplicationEventPublisher events,
                        Fetches fetches) {
            return new RailCache(sources, preferences, events, Clock.systemUTC(), cacheProperties(),
                    new ExecutorServiceAdapter(fetches.queued::add));
        }
        @Bean Reader reader(RailCache cache) { return new Reader(cache); }
    }

    /** The rail cache's loads, which wait until the test runs them, so a load is in flight until then. */
    static final class Fetches {
        final List<Runnable> queued = new ArrayList<>();

        /** Runs the loads, and the loads they start, until none is left. */
        void runAll() {
            while (!queued.isEmpty()) {
                List<Runnable> now = List.copyOf(queued);
                queued.clear();
                now.forEach(Runnable::run);
            }
        }
    }

    /**
     * Reads every rail as soon as it hears that the rails changed, as a dashboard tab or a connected Mac does, only
     * at once, so it starts a rail listed anew before anything else can.
     */
    static final class Reader {
        private final RailCache cache;

        Reader(RailCache cache) { this.cache = cache; }

        @EventListener public void read(RailsChangedEvent event) { cache.snapshots(); }
    }
}

class WorkflowDisabledSetupTest extends ModulesOffTest {
    @Test void noEditorAdviceServiceOrRoutesExistWhenModuleIsDisabled() throws Exception {
        assertThat(context.getBeanNamesForType(WorkflowSetupController.class)).isEmpty();
        assertThat(context.getBeanNamesForType(WorkflowSetupSection.class)).isEmpty();
        assertThat(context.getBeanNamesForType(WorkflowTestService.class)).isEmpty();
        assertThat(context.getBeansOfType(RouteStrategy.class).values())
                .noneMatch(strategy -> strategy instanceof RefStrategy<?> ref && ref.type() == WorkflowCastRef.class);
        var html = mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/setup"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).doesNotContain("id=\"workflows\"", "/setup/workflows/new");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/setup/workflows/new"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        for (String suffix : List.of("", "/test", "/remove", "/enabled", "/remove-invalid")) {
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/setup/workflows/w-0123456789ab" + suffix))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
        }
        assertThat(java.nio.file.Files.exists(dataDir().resolve("secrets.json"))).isFalse();
    }
}

@org.springframework.boot.test.context.SpringBootTest(properties = {"home-control.jellyfin.enabled=false",
        "home-control.youtube.enabled=false", "home-control.tmdb.enabled=false", "home-control.sports.enabled=false", "home-control.pinned.enabled=false"})
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
class WorkflowOnlySetupTest {
    @org.springframework.beans.factory.annotation.Autowired org.springframework.test.web.servlet.MockMvc mvc;
    @org.springframework.test.context.DynamicPropertySource
    static void data(org.springframework.test.context.DynamicPropertyRegistry registry) throws java.io.IOException {
        String directory = java.nio.file.Files.createTempDirectory("workflow-editor-only").toString();
        registry.add("home-control.data-dir", () -> directory);
    }
    @Test void workflowSummaryRemainsVisibleAsTheOnlySourceModule() throws Exception {
        String html = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/setup"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(html).contains("href=\"#connections\"", "id=\"connections\"", "id=\"workflows\"", "/setup/workflows/new")
                .doesNotContain("id=\"pinned\"", "id=\"jellyfin\"", "id=\"tmdb\"", "id=\"youtube\"", "id=\"sports\"");
    }
}
