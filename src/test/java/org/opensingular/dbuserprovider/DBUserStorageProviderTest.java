package org.opensingular.dbuserprovider;

import org.h2.jdbcx.JdbcDataSource;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.keycloak.common.util.MultivaluedHashMap;
import org.keycloak.component.ComponentModel;
import org.keycloak.models.*;
import org.keycloak.storage.federated.UserFederatedStorageProvider;
import org.opensingular.dbuserprovider.persistence.TestDataSourceProvider;
import org.opensingular.dbuserprovider.persistence.UserRepositoryTest;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class DBUserStorageProviderTest {
    private KeycloakSession session;
    private KeycloakTransactionManager transaction;
    private RealmModel realm;
    private ComponentModel model;
    private UserFederatedStorageProvider storage;
    private TestDataSourceProvider dataSourceProvider;
    private DBUserStorageProvider provider;
    private Connection keeper;

    @Before
    public void setUp() throws SQLException {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
        keeper = source.getConnection();
        try (Statement statement = keeper.createStatement()) {
            statement.execute("create table users (id varchar primary key, username varchar, email varchar, password_hash varchar)");
            statement.execute("insert into users values ('1', 'alice', 'alice@example.test', "
                    + "'2bb80d537b1da3e38bd30361aa855686bde0eacd7162fef6a25fe97bf527a25b')");
            statement.execute("insert into users values ('2', 'bob', 'bob@example.test', null)");
            statement.execute("insert into users values ('3', 'carol', 'carol@example.test', null)");
        }
        dataSourceProvider = new TestDataSourceProvider(source);
        session = mock(KeycloakSession.class);
        transaction = mock(KeycloakTransactionManager.class);
        realm = mock(RealmModel.class);
        storage = mock(UserFederatedStorageProvider.class);
        model = new ComponentModel();
        model.setId("provider-1");
        model.setParentId("realm-a");
        when(realm.getId()).thenReturn("realm-a");
        when(session.getTransactionManager()).thenReturn(transaction);
        when(session.userFederatedStorage()).thenReturn(storage);
        when(storage.getAttributes(eq(realm), anyString())).thenAnswer(invocation -> new MultivaluedHashMap<>());
        provider = newProvider();
    }

    private DBUserStorageProvider newProvider() {
        return new DBUserStorageProvider(session, model, dataSourceProvider,
                UserRepositoryTest.configuration(), () -> {});
    }

    @After
    public void tearDown() throws SQLException {
        if (provider != null) {
            provider.close();
        }
        if (dataSourceProvider != null) {
            dataSourceProvider.close();
        }
        if (keeper != null) {
            keeper.close();
        }
    }

    @Test
    public void searchesReturnMultipleUsersAndRespectPage() {
        assertEquals(3, provider.getUsers(realm).size());
        assertEquals("bob", provider.searchForUser("", realm, 1, 1).get(0).getUsername());
        assertEquals(1, provider.searchForUser(Collections.singletonMap(UserModel.SEARCH, "a%"),
                realm, 0, 2).size());
        assertEquals(3, provider.searchForUserStream("", realm, null, null).count());
    }

    @Test
    public void stringSearchCountUsesSqlInsteadOfInstantiatingAdapters() {
        assertEquals(1, provider.getUsersCount("a%", realm));
        verifyNoInteractions(storage);
    }

    @Test
    public void mapSearchCountUsesSameFilterWithoutInstantiatingAdapters() {
        assertEquals(1, provider.getUsersCount(Collections.singletonMap(UserModel.SEARCH, "a%"), realm));
        assertEquals(3, provider.getUsersCount(Collections.emptyMap(), realm));
        verifyNoInteractions(storage);
    }

    @Test
    public void failedSynchronizationAbortsEnumerationAndNextRequestCanSucceed() {
        IllegalStateException failure = new IllegalStateException("rolled back");
        doThrow(failure).when(storage).setAttribute(eq(realm), anyString(), anyString(), anyList());
        assertSame(failure, assertThrows(IllegalStateException.class, () -> provider.getUsers(realm)));
        verify(storage, never()).getAttributes(realm, "f:provider-1:2");
        verify(storage, never()).getAttributes(realm, "f:provider-1:3");
        provider.close();

        doNothing().when(storage).setAttribute(eq(realm), anyString(), anyString(), anyList());
        session = mock(KeycloakSession.class);
        KeycloakTransactionManager nextTransaction = mock(KeycloakTransactionManager.class);
        when(session.getTransactionManager()).thenReturn(nextTransaction);
        when(session.userFederatedStorage()).thenReturn(storage);
        provider = newProvider();
        assertEquals(3, provider.getUsers(realm).size());
        verify(transaction, never()).commit();
        verify(transaction, never()).rollback();
        verify(nextTransaction, never()).commit();
        verify(nextTransaction, never()).rollback();
    }

    @Test
    public void rollbackOnlyStopsBeforeLoadingNextUser() {
        AtomicBoolean rollbackOnly = new AtomicBoolean();
        when(transaction.getRollbackOnly()).thenAnswer(invocation -> rollbackOnly.get());
        doAnswer(invocation -> {
            rollbackOnly.set(true);
            return null;
        }).when(storage).setAttribute(eq(realm), eq("f:provider-1:1"), anyString(), anyList());

        assertThrows(IllegalStateException.class, () -> provider.getUsers(realm));
        verify(storage, never()).getAttributes(realm, "f:provider-1:2");
        clearInvocations(storage);
        assertThrows(IllegalStateException.class, () -> provider.getUserByUsername("alice", realm));
        verifyNoInteractions(storage);

        rollbackOnly.set(false);
        assertEquals("alice", provider.getUserById("f:provider-1:1", realm).getUsername());
        verify(transaction, never()).commit();
        verify(transaction, never()).rollback();
    }

    @Test
    public void lookupAndPasswordValidationKeepIdentifiersAndCredentialBehavior() {
        UserModel user = provider.getUserByUsername("alice", realm);
        assertEquals("f:provider-1:1", user.getId());
        assertEquals(user.getId(), provider.getUserById(user.getId(), realm).getId());
        assertTrue(provider.isValid(realm, user, UserCredentialModel.password("secret")));
        assertFalse(provider.isValid(realm, user, UserCredentialModel.password("incorrect")));
    }

    @Test
    public void sameExternalIdentityInDifferentRealmsUsesSeparateDataSourcesAndAttributes() throws SQLException {
        JdbcDataSource otherSource = new JdbcDataSource();
        otherSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
        RealmModel otherRealm = mock(RealmModel.class);
        when(otherRealm.getId()).thenReturn("realm-b");
        ComponentModel otherModel = new ComponentModel();
        otherModel.setId("provider-2");
        otherModel.setParentId("realm-b");
        KeycloakSession otherSession = mock(KeycloakSession.class);
        KeycloakTransactionManager otherTransaction = mock(KeycloakTransactionManager.class);
        when(otherSession.getTransactionManager()).thenReturn(otherTransaction);
        when(otherSession.userFederatedStorage()).thenReturn(storage);
        when(storage.getAttributes(eq(otherRealm), anyString())).thenAnswer(invocation -> new MultivaluedHashMap<>());

        DBUserStorageProvider otherProvider = null;
        try (Connection otherKeeper = otherSource.getConnection();
             TestDataSourceProvider otherDataSource = new TestDataSourceProvider(otherSource)) {
            otherProvider = new DBUserStorageProvider(otherSession, otherModel,
                    otherDataSource, UserRepositoryTest.configuration(), () -> {});
            try (Statement statement = otherKeeper.createStatement()) {
                statement.execute("create table users (id varchar primary key, username varchar, email varchar, password_hash varchar)");
                statement.execute("insert into users values ('1', 'alice', 'alice@realm-b.test', '"
                        + DigestUtils.sha256Hex("other-secret") + "')");
            }
            UserModel first = provider.getUserByUsername("alice", realm);
            UserModel second = otherProvider.getUserByUsername("alice", otherRealm);
            assertEquals("f:provider-1:1", first.getId());
            assertEquals("f:provider-2:1", second.getId());
            assertEquals(second.getId(), otherProvider.getUserById(second.getId(), otherRealm).getId());
            assertEquals(3, provider.getUsersCount(realm));
            assertEquals(1, otherProvider.getUsersCount(otherRealm));
            assertEquals(1, otherProvider.searchForUser("a%", otherRealm, 0, 1).size());
            assertTrue(provider.isValid(realm, first, UserCredentialModel.password("secret")));
            assertTrue(otherProvider.isValid(otherRealm, second, UserCredentialModel.password("other-secret")));
            assertFalse(otherProvider.isValid(otherRealm, second, UserCredentialModel.password("secret")));
            assertFalse(provider.isValid(realm, first, UserCredentialModel.password("other-secret")));
            verify(storage, atLeastOnce()).setAttribute(realm, first.getId(), "EMAIL",
                    Collections.singletonList("alice@example.test"));
            verify(storage, atLeastOnce()).setAttribute(otherRealm, second.getId(), "EMAIL",
                    Collections.singletonList("alice@realm-b.test"));
            verify(storage, never()).getAttributes(realm, second.getId());
            verify(storage, never()).getAttributes(otherRealm, first.getId());
            when(transaction.getRollbackOnly()).thenReturn(true);
            assertThrows(IllegalStateException.class, () -> provider.getUserByUsername("alice", realm));
            assertTrue(otherProvider.isValid(otherRealm, second, UserCredentialModel.password("other-secret")));
            assertEquals(1, otherProvider.getUsers(otherRealm).size());
            verify(otherTransaction, never()).commit();
            verify(otherTransaction, never()).rollback();
        } finally {
            if (otherProvider != null) {
                otherProvider.close();
            }
        }
    }
}
