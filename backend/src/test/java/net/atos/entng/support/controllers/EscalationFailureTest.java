package net.atos.entng.support.controllers;

import fr.wseduc.webutils.Either;
import io.vertx.core.Handler;
import io.vertx.core.json.JsonObject;
import net.atos.entng.support.services.TicketServiceSql;
import org.entcore.common.user.UserInfos;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;
import org.powermock.reflect.Whitebox;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

/** Un envoi qui n'aboutit pas ne doit jamais laisser le ticket « en cours de transmission ». */
public class EscalationFailureTest {

    private final TicketServiceSql sql = Mockito.mock(TicketServiceSql.class);
    private final UserInfos user = new UserInfos();
    private TicketController controller;

    @Before
    public void setUp() throws Exception {
        controller = Whitebox.newInstance(TicketController.class);
        remplacer("ticketServiceSql", sql);
    }

    /** Remplace un champ, même « final » ou hérité (PowerMock ne sait pas le faire avec ce Java). */
    private void remplacer(String nom, Object valeur) throws Exception {
        Class<?> classe = TicketController.class;
        while (java.util.Arrays.stream(classe.getDeclaredFields()).noneMatch(f -> f.getName().equals(nom))) {
            classe = classe.getSuperclass();
        }
        java.lang.reflect.Field champ = classe.getDeclaredField(nom);
        champ.setAccessible(true);
        champ.set(controller, valeur);
    }

    private void marquerEchec(Number demande) throws Exception {
        java.lang.reflect.Method methode = TicketController.class
                .getDeclaredMethod("markEscalationFailed", String.class, UserInfos.class, Number.class);
        methode.setAccessible(true);
        methode.invoke(controller, "12", user, demande);
    }

    private void verifierEchec() {
        Mockito.verify(sql).endFailedEscalation(eq("12"), eq(user), any());
    }

    @Test
    public void demandeCreeeMaisNonEnregistree() throws Exception {
        marquerEchec(500L);
        verifierEchec();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void enregistrementImpossibleNeLancePasDException() throws Exception {
        Mockito.doAnswer(call -> {
            ((Handler<Either<String, JsonObject>>) call.getArgument(2)).handle(new Either.Left<>("base arrêtée"));
            return null;
        }).when(sql).endFailedEscalation(any(), any(), any());
        marquerEchec(null);
        verifierEchec();
    }
}
