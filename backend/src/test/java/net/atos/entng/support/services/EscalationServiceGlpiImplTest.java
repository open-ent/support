package net.atos.entng.support.services;

import io.vertx.core.json.JsonObject;
import net.atos.entng.support.Attachment;
import net.atos.entng.support.Comment;
import net.atos.entng.support.Ticket;
import net.atos.entng.support.enums.BugTracker;
import net.atos.entng.support.enums.BugTrackerSyncType;
import net.atos.entng.support.enums.TicketStatus;
import net.atos.entng.support.services.impl.EscalationServiceGlpiImpl;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Tests des fonctions pures de l'escalade GLPI (statuts, adresse, contenus). Aucun appel réseau. */
public class EscalationServiceGlpiImplTest {

    // ---- statuts GLPI (1 à 6) vers statuts de l'ENT
    @Test
    public void statutsEnCoursDeTraitement_sontOuverts() {
        assertEquals(TicketStatus.OPENED, EscalationServiceGlpiImpl.statutEnt(1)); // Nouveau
        assertEquals(TicketStatus.OPENED, EscalationServiceGlpiImpl.statutEnt(2)); // En cours (attribué)
        assertEquals(TicketStatus.OPENED, EscalationServiceGlpiImpl.statutEnt(3)); // En cours (planifié)
    }

    @Test
    public void statutEnAttente_devientWaiting() {
        assertEquals(TicketStatus.WAITING, EscalationServiceGlpiImpl.statutEnt(4));
    }

    @Test
    public void statutResoluEtClos() {
        assertEquals(TicketStatus.RESOLVED, EscalationServiceGlpiImpl.statutEnt(5));
        assertEquals(TicketStatus.CLOSED, EscalationServiceGlpiImpl.statutEnt(6));
    }

    @Test
    public void statutInconnu_resteOuvert_jamaisFerme() {
        assertEquals(TicketStatus.OPENED, EscalationServiceGlpiImpl.statutEnt(0));
        assertEquals(TicketStatus.OPENED, EscalationServiceGlpiImpl.statutEnt(99));
    }

    // ---- adresse de GLPI
    @Test
    public void adresseHttps_donnePort443EtSsl() {
        JsonObject c = EscalationServiceGlpiImpl.clientDepuisUrl("https://glpi.ent-scolaire.fr");
        assertEquals("glpi.ent-scolaire.fr", c.getString("host"));
        assertEquals(443, (int) c.getInteger("port"));
        assertTrue(c.getBoolean("ssl"));
        assertEquals("", c.getString("chemin"));
    }

    @Test
    public void adresseHttpAvecPortEtChemin_estDecomposee() {
        JsonObject c = EscalationServiceGlpiImpl.clientDepuisUrl("http://localhost:9081/glpi/");
        assertEquals("localhost", c.getString("host"));
        assertEquals(9081, (int) c.getInteger("port"));
        assertFalse(c.getBoolean("ssl"));
        assertEquals("/glpi", c.getString("chemin"));
    }

    @Test
    public void adresseVide_neLevePasDException() {
        JsonObject c = EscalationServiceGlpiImpl.clientDepuisUrl("");
        assertEquals("localhost", c.getString("host"));
    }

    // ---- contenus envoyés à GLPI
    @Test
    public void echapperHtml_neutraliseLesBalises() {
        assertEquals("&lt;script&gt;alert(&quot;x&quot;)&lt;/script&gt; &amp; fin",
                EscalationServiceGlpiImpl.echapperHtml("<script>alert(\"x\")</script> & fin"));
        assertEquals("", EscalationServiceGlpiImpl.echapperHtml(null));
    }

    @Test
    public void corpsSuivi_contientItemtypeEtItemsId() {
        // Sans ces deux champs GLPI répond « You don't have permission », même pour un super-administrateur.
        JsonObject input = EscalationServiceGlpiImpl.corpsSuivi(42L, "Bonjour").getJsonObject("input");
        assertEquals("Ticket", input.getString("itemtype"));
        assertEquals(42L, (long) input.getLong("items_id"));
        assertEquals("Bonjour", input.getString("content"));
    }

    @Test
    public void corpsCreation_titreVide_devientSansTitre() {
        assertEquals("(sans titre)",
                EscalationServiceGlpiImpl.corpsCreation("", "x").getJsonObject("input").getString("name"));
        assertEquals("Imprimante en panne",
                EscalationServiceGlpiImpl.corpsCreation("Imprimante en panne", "x").getJsonObject("input").getString("name"));
    }

    @Test
    public void contenuTicket_inclutEnTeteDescriptionEtPiecesJointes() {
        Ticket t = new Ticket(42);
        t.category = "Messagerie";
        t.description = "Ligne 1\nLigne <2>";
        t.attachments.add(new Attachment(1L, "capture.png"));

        String html = EscalationServiceGlpiImpl.contenuTicket(t, "Jeanne Martin", "Collège Les Lilas (0291104T)");
        assertTrue(html.contains("Jeanne Martin"));
        assertTrue(html.contains("Collège Les Lilas (0291104T)"));
        assertTrue(html.contains("Messagerie"));
        assertTrue(html.contains("n° 42"));
        assertTrue("saut de ligne converti", html.contains("Ligne 1<br>Ligne &lt;2&gt;"));
        assertTrue("pièce jointe nommée mais non transmise", html.contains("capture.png") && html.contains("non transmises"));
    }

    @Test
    public void contenuSuivi_nommeLAuteurEtEchappe() {
        String html = EscalationServiceGlpiImpl.contenuSuivi(new Comment("a < b", "Paul Durand"));
        assertTrue(html.contains("Paul Durand"));
        assertTrue(html.contains("a &lt; b"));
    }

    // ---- énumération
    @Test
    public void glpi_estSynchroneEtLitLesChampsDeGlpi() {
        assertEquals(BugTrackerSyncType.SYNC, BugTracker.GLPI.getBugTrackerSyncType());
        assertEquals("->>'date_mod'", BugTracker.GLPI.getLastIssueUpdateFromPostgresqlJson());
        assertEquals("->>'date_creation'", BugTracker.GLPI.getIssueCreationFromPostgresqlJson());
        assertEquals("#>>'{status}'", BugTracker.GLPI.getStatusIdFromPostgresqlJson());
        assertEquals(BugTracker.GLPI, BugTracker.valueOf("glpi".toUpperCase()));
    }
}
