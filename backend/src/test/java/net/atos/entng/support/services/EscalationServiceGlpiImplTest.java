package net.atos.entng.support.services;

import io.vertx.core.json.JsonObject;
import net.atos.entng.support.Attachment;
import net.atos.entng.support.Comment;
import net.atos.entng.support.Ticket;
import net.atos.entng.support.enums.BugTracker;
import net.atos.entng.support.enums.BugTrackerSyncType;
import net.atos.entng.support.enums.TicketStatus;
import net.atos.entng.support.services.impl.EscalationServiceGlpiImpl;
import io.vertx.core.json.JsonArray;
import io.vertx.core.buffer.Buffer;
import java.time.ZoneId;
import java.util.List;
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
        assertTrue("pièce jointe nommée", html.contains("capture.png") && html.contains("Pièces jointes"));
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

    // ---- dates : l'ENT lit « 2026-12-29T09:35:47Z », GLPI écrit « 2026-12-29 09:35:47 »
    @Test
    public void dateIso_convertitUtcEtFuseauLocal() {
        assertEquals("2026-12-29T09:35:47Z", EscalationServiceGlpiImpl.dateIso("2026-12-29 09:35:47", ZoneId.of("UTC")));
        // Paris est à UTC+1 en décembre
        assertEquals("2026-12-29T09:35:47Z", EscalationServiceGlpiImpl.dateIso("2026-12-29 10:35:47", ZoneId.of("Europe/Paris")));
        // Paris est à UTC+2 en été
        assertEquals("2026-07-01T08:00:00Z", EscalationServiceGlpiImpl.dateIso("2026-07-01 10:00:00", ZoneId.of("Europe/Paris")));
    }

    @Test
    public void dateIso_absenteOuIllisible_donneNull() {
        assertEquals(null, EscalationServiceGlpiImpl.dateIso(null, ZoneId.of("UTC")));
        assertEquals(null, EscalationServiceGlpiImpl.dateIso("", ZoneId.of("UTC")));
        assertEquals(null, EscalationServiceGlpiImpl.dateIso("hier", ZoneId.of("UTC")));
        assertEquals(null, EscalationServiceGlpiImpl.dateIso("2026-12-29T09:35:47Z", ZoneId.of("UTC")));
    }

    // ---- statut synchronisé : un ticket « En attente » côté ENT n'est pas rouvert par un simple « en cours » de GLPI
    @Test
    public void statutSynchronise_enAttenteResteEnAttenteSiGlpiEnCours() {
        assertEquals(TicketStatus.WAITING, EscalationServiceGlpiImpl.statutSynchronise(TicketStatus.WAITING, 2));
        assertEquals(TicketStatus.RESOLVED, EscalationServiceGlpiImpl.statutSynchronise(TicketStatus.WAITING, 5));
        assertEquals(TicketStatus.CLOSED, EscalationServiceGlpiImpl.statutSynchronise(TicketStatus.WAITING, 6));
        assertEquals(TicketStatus.OPENED, EscalationServiceGlpiImpl.statutSynchronise(TicketStatus.OPENED, 3));
        assertEquals(TicketStatus.WAITING, EscalationServiceGlpiImpl.statutSynchronise(TicketStatus.OPENED, 4));
    }

    // ---- texte des réponses de GLPI (HTML renvoyé déjà échappé)
    @Test
    public void htmlVersTexte_decodeEtRetireLesBalises() {
        assertEquals("Merci & à bientôt",
                EscalationServiceGlpiImpl.htmlVersTexte("&lt;p&gt;Merci &amp;amp; à bientôt&lt;/p&gt;"));
        assertEquals("Ligne 1\nLigne 2",
                EscalationServiceGlpiImpl.htmlVersTexte("<p>Ligne 1<br />Ligne 2</p>"));
        assertEquals("", EscalationServiceGlpiImpl.htmlVersTexte(null));
    }

    // ---- recherche des tickets modifiés
    @Test
    public void urlRechercheModifies_encodeLaDateEtDemandeLesTroisColonnes() {
        String url = EscalationServiceGlpiImpl.urlRechercheModifies("2026-12-29 09:35:47");
        assertTrue(url.startsWith("/search/Ticket?"));
        assertTrue("date encodée sans espace ni signe plus", url.contains("value%5D=2026-12-29%2009%3A35%3A47"));
        assertTrue(url.contains("forcedisplay%5B0%5D=2") && url.contains("forcedisplay%5B1%5D=12") && url.contains("forcedisplay%5B2%5D=19"));
        assertFalse("pas de crochet ni d'espace bruts", url.contains("[") || url.contains(" "));
    }

    @Test
    public void lignesRecherche_litIdStatutEtDate() {
        JsonObject rep = new JsonObject().put("totalcount", 2).put("data", new JsonArray()
                .add(new JsonObject().put("2", 41).put("12", 2).put("19", "2026-12-29 09:00:00"))
                .add(new JsonObject().put("2", "42").put("12", "5").put("19", "2026-12-29 10:00:00")));
        List<JsonObject> l = EscalationServiceGlpiImpl.lignesRecherche(rep);
        assertEquals(2, l.size());
        assertEquals(41L, (long) l.get(0).getLong("id"));
        assertEquals(5, (int) l.get(1).getInteger("status"));
        assertEquals("2026-12-29 10:00:00", l.get(1).getString("date_mod"));
    }

    @Test
    public void lignesRecherche_reponseVideOuSansData_donneListeVide() {
        assertEquals(0, EscalationServiceGlpiImpl.lignesRecherche(new JsonObject()).size());
        assertEquals(0, EscalationServiceGlpiImpl.lignesRecherche(null).size());
        assertEquals(0, EscalationServiceGlpiImpl.lignesRecherche(new JsonObject().put("totalcount", 0)).size());
    }

    // ---- envoi d'un document
    @Test
    public void corpsMultipart_contientManifesteEtFichier() {
        Buffer b = EscalationServiceGlpiImpl.corpsMultipart("FRONT", "capture \"x\".png", "image/png", new byte[]{1, 2, 3}, 42L);
        String t = b.toString(java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(t.startsWith("--FRONT\r\n"));
        assertTrue(t.contains("name=\"uploadManifest\""));
        assertTrue(t.contains("\"items_id\":42") && t.contains("\"itemtype\":\"Ticket\""));
        assertTrue("guillemets du nom neutralisés", t.contains("filename=\"capture _x_.png\""));
        assertTrue(t.contains("Content-Type: image/png"));
        assertTrue(t.endsWith("\r\n--FRONT--\r\n"));
    }
}
