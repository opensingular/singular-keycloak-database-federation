package org.opensingular.dbuserprovider.model;

import org.junit.Before;
import org.junit.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.storage.federated.UserFederatedStorageProvider;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class UserAdapterTest {
    private KeycloakSession session;
    private RealmModel realm;
    private ComponentModel model;
    private UserFederatedStorageProvider storage;
    private final Map<String, List<String>> attributes = new ConcurrentHashMap<>();

    @Before
    public void setUp() {
        session = mock(KeycloakSession.class);
        realm = mock(RealmModel.class);
        storage = mock(UserFederatedStorageProvider.class);
        model = new ComponentModel();
        model.setId("provider-1");
        when(session.userFederatedStorage()).thenReturn(storage);
        when(storage.getAttributes(realm, "f:provider-1:42")).thenAnswer(invocation -> {
            MultivaluedHashMap<String, String> copy = new MultivaluedHashMap<>();
            attributes.forEach((key, values) -> copy.put(key, new java.util.ArrayList<>(values)));
            return copy;
        });
        doAnswer(invocation -> {
            attributes.put(invocation.getArgument(2), invocation.getArgument(3));
            return null;
        }).when(storage).setAttribute(eq(realm), eq("f:provider-1:42"), anyString(), anyList());
    }

    private Map<String, String> data() {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("id", "42");
        data.put("username", "alice");
        data.put("email", "new@example.test");
        data.put("department", "operations");
        return data;
    }

    private UserAdapter lookup(boolean overwrite) {
        return new UserAdapter(session, realm, model, data(), overwrite);
    }

    @Test
    public void repeatedLookupDoesNotRewritePersistedMergedEmail() {
        attributes.put("EMAIL", Collections.singletonList("old@example.test"));
        UserAdapter first = lookup(false);
        assertEquals("old@example.test", first.getEmail());
        assertEquals(Arrays.asList("old@example.test", "new@example.test"), first.getAttribute("email"));
        clearInvocations(storage);

        UserAdapter second = lookup(false);
        assertEquals(first.getId(), second.getId());
        assertEquals("old@example.test", second.getEmail());
        assertEquals("operations", second.getFirstAttribute("department"));
        verify(storage, never()).setAttribute(any(), anyString(), anyString(), anyList());
    }

    @Test
    public void overwriteAndKeycloakOnlyAttributesArePreserved() {
        attributes.put("EMAIL", Collections.singletonList("old@example.test"));
        attributes.put("keycloakOnly", Collections.singletonList("retained"));
        UserAdapter user = lookup(true);
        assertEquals("new@example.test", user.getEmail());
        assertEquals("retained", user.getFirstAttribute("keycloakOnly"));
        clearInvocations(storage);
        lookup(true);
        verify(storage, never()).setAttribute(any(), anyString(), anyString(), anyList());
    }

    @Test
    public void mappedNameHistoryIsNotRewrittenWhenDatabaseValueIsUnchanged() {
        Map<String, String> data = data();
        data.put("firstName", "New");
        data.put("lastName", "Surname");
        attributes.put("FIRST_NAME", Arrays.asList("Old", "New"));
        attributes.put("LAST_NAME", Arrays.asList("Previous", "Surname"));
        new UserAdapter(session, realm, model, data, false);
        verify(storage, never()).setAttribute(eq(realm), anyString(), eq("FIRST_NAME"), anyList());
        verify(storage, never()).setAttribute(eq(realm), anyString(), eq("LAST_NAME"), anyList());
    }

    @Test
    public void blankDatabaseValueRetainsOrClearsAccordingToOverwriteFlag() {
        Map<String, String> data = data();
        data.put("department", "   ");
        attributes.put("department", Collections.singletonList("operations"));
        new UserAdapter(session, realm, model, data, false);
        assertEquals(Collections.singletonList("operations"), attributes.get("department"));
        new UserAdapter(session, realm, model, data, true);
        assertTrue(attributes.get("department").isEmpty());
    }

    @Test
    public void storageFailurePropagatesRatherThanReturningPartialUser() {
        IllegalStateException failure = new IllegalStateException("transaction rolled back");
        doThrow(failure).when(storage).setAttribute(any(), anyString(), anyString(), anyList());
        assertSame(failure, assertThrows(IllegalStateException.class, () -> lookup(false)));
    }

    @Test
    public void concurrentLookupsOfAlreadySynchronizedUserDoNotWrite() throws Exception {
        lookup(false);
        attributes.put("EMAIL", Arrays.asList("old@example.test", "new@example.test"));
        clearInvocations(storage);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            java.util.concurrent.Callable<String> request = () -> {
                KeycloakSession requestSession = mock(KeycloakSession.class);
                when(requestSession.userFederatedStorage()).thenReturn(storage);
                start.await();
                return new UserAdapter(requestSession, realm, model, data(), false).getId();
            };
            Future<String> first = executor.submit(request);
            Future<String> second = executor.submit(request);
            start.countDown();
            assertEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            verify(storage, never()).setAttribute(any(), anyString(), anyString(), anyList());
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
