package net.atos.entng.support.services;

import io.vertx.core.Future;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import net.atos.entng.support.enums.BugTracker;
import org.junit.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class SupportToolsTest {

    private final StructureToolService choices = Mockito.mock(StructureToolService.class);

    private static JsonObject glpi(String key, String url) {
        return new JsonObject().put("key", key).put("type", "GLPI").put("glpi-url", url)
                .put("glpi-app-token", "a").put("glpi-user-token", "u");
    }

    private static List<SupportTools.Definition> read(JsonObject... tools) {
        return new ArrayList<>(SupportTools.definitions(new JsonObject().put("bug-tracker-name", "GitHub")
                .put("glpi-url", "https://commun").put("support-tools", new JsonArray(Arrays.asList((Object[]) tools)))));
    }

    private static List<String> keys(List<SupportTools.Definition> definitions) {
        return definitions.stream().map(d -> d.key).collect(Collectors.toList());
    }

    private SupportTools.Tool tool(BugTracker type, String key) {
        final EscalationService service = Mockito.mock(EscalationService.class);
        Mockito.when(service.getBugTrackerType()).thenReturn(type);
        return new SupportTools.Tool(key, key, service, null);
    }

    private SupportTools tools() {
        return new SupportTools(Arrays.asList(tool(BugTracker.GITHUB, "GITHUB"), tool(BugTracker.GLPI, "GLPI"),
                tool(BugTracker.GLPI, "GLPI-BRETAGNE")), choices);
    }

    @Test
    public void sansListeSeulLOutilParDefaut() {
        assertEquals(Collections.singletonList("GITHUB"), keys(read()));
        assertEquals("REDMINE", SupportTools.definitions(new JsonObject()).iterator().next().key);
    }

    @Test
    public void deuxGlpiGardentChacunLeurAdresse() {
        final List<SupportTools.Definition> found = read(glpi("GLPI", "https://un"), glpi("glpi-bretagne", "https://deux"));
        assertEquals(Arrays.asList("GITHUB", "GLPI", "GLPI-BRETAGNE"), keys(found));
        assertEquals("https://un", found.get(1).config.getString("glpi-url"));
        assertEquals("https://deux", found.get(2).config.getString("glpi-url"));
        assertFalse(found.get(2).config.containsKey("support-tools"));
    }

    @Test
    public void secondGlpiSansSaConnexionEstIgnore() {
        // sinon il reprendrait l'adresse « https://commun »
        final JsonObject incomplete = glpi("GLPI-BRETAGNE", "https://deux");
        incomplete.remove("glpi-url");
        assertEquals(Collections.singletonList("GITHUB"), keys(read(incomplete)));
    }

    @Test
    public void niSecondGitHubNiPivotEnPlus() {
        final JsonObject github = new JsonObject().put("key", "GITHUB-BRETAGNE").put("type", "GITHUB")
                .put("github_token", "t").put("github_owner", "o").put("github_repo", "r");
        assertEquals(Collections.singletonList("GITHUB"), keys(read(github, new JsonObject().put("type", "PIVOT"))));
        // PIVOT reste possible comme outil de la plateforme
        assertEquals("PIVOT", SupportTools.definitions(new JsonObject().put("bug-tracker-name", "PIVOT")
                .put("support-tools", new JsonArray().add(new JsonObject().put("type", "PIVOT"))))
                .iterator().next().key);
    }

    @Test
    public void lignesInvalidesIgnorees() {
        assertEquals(Collections.singletonList("GITHUB"), keys(read(new JsonObject().put("type", "ITOP"),
                glpi("NONE", "https://x"), glpi("DEFAULT", "https://x"), glpi("a'b", "https://x"),
                new JsonObject().put("type", "ZENDESK").put("key", "ZENDESK-2"))));
    }

    @Test
    public void chaqueEtablissementASonOutil() {
        Mockito.when(choices.getTool("suit-la-plateforme")).thenReturn(Future.succeededFuture());
        Mockito.when(choices.getTool("bretagne")).thenReturn(Future.succeededFuture("GLPI-BRETAGNE"));
        assertEquals("GITHUB", tools().forStructure("suit-la-plateforme").result().key);
        assertEquals("GLPI-BRETAGNE", tools().forStructure("bretagne").result().key);
    }

    @Test
    public void aucunOutilEtOutilRetireSontRefuses() {
        Mockito.when(choices.getTool("aucun")).thenReturn(Future.succeededFuture("NONE"));
        Mockito.when(choices.getTicketTool("12")).thenReturn(Future.succeededFuture("ZENDESK"));
        assertEquals(SupportTools.ERROR_NONE, tools().forStructure("aucun").cause().getMessage());
        // jamais de repli silencieux sur l'outil par défaut
        assertEquals(SupportTools.ERROR_UNAVAILABLE, tools().forTicket("12").cause().getMessage());
    }

    @Test
    public void escaladeDesactivee() {
        Mockito.when(choices.getTool("x")).thenReturn(Future.succeededFuture());
        final SupportTools none = new SupportTools(Collections.emptyList(), choices);
        assertTrue(none.all().isEmpty());
        assertNull(none.forBusEvents());
        assertEquals(SupportTools.ERROR_UNAVAILABLE, none.forStructure("x").cause().getMessage());
    }

    @Test
    public void evenementsDuBusVersLOutilAsynchrone() {
        assertEquals("GITHUB", tools().forBusEvents().key);
        assertEquals("PIVOT", new SupportTools(Arrays.asList(tool(BugTracker.GITHUB, "GITHUB"),
                tool(BugTracker.PIVOT, "PIVOT")), choices).forBusEvents().key);
    }
}
