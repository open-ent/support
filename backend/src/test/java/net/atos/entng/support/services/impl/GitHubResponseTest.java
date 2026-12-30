package net.atos.entng.support.services.impl;

import org.junit.Test;

import static org.junit.Assert.*;

public class GitHubResponseTest {

    @Test
    public void demandeCreee() {
        assertEquals(Long.valueOf(500), EscalationServiceGitHubImpl.createdIssue(201, "{\"number\":500}").id.get());
    }

    @Test
    public void refusOuReponseIllisibleDonnentUnEchecSansException() {
        assertNull(EscalationServiceGitHubImpl.createdIssue(403, "{\"message\":\"Forbidden\"}"));
        assertNull(EscalationServiceGitHubImpl.createdIssue(201, "<html>erreur</html>"));
        assertNull(EscalationServiceGitHubImpl.createdIssue(201, "{}"));
        assertNull(EscalationServiceGitHubImpl.createdIssue(201, "{\"number\":\"x\"}"));
    }
}
