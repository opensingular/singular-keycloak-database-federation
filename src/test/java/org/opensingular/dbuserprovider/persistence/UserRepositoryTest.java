package org.opensingular.dbuserprovider.persistence;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.opensingular.dbuserprovider.DBUserStorageException;
import org.opensingular.dbuserprovider.model.QueryConfigurations;
import org.opensingular.dbuserprovider.util.PagingUtil;
import org.mindrot.jbcrypt.BCrypt;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

public class UserRepositoryTest {
    private JdbcDataSource dataSource;
    private Connection keeper;
    private TestDataSourceProvider provider;
    private UserRepository repository;

    public static QueryConfigurations configuration() {
        String selection = "select id as \"id\", username as \"username\", email as \"email\" from users";
        return new QueryConfigurations("select count(*) from users", selection + " order by id",
                selection + " where id = ?", selection + " where username = ?",
                selection + " where username like ? order by id",
                "select password_hash from users where username = ?", "SHA-256",
                RDBMS.POSTGRESQL, false, false);
    }

    @Before
    public void setUp() throws SQLException {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL");
        keeper = dataSource.getConnection();
        try (Statement statement = keeper.createStatement()) {
            statement.execute("create table users (id varchar primary key, username varchar, email varchar, password_hash varchar)");
            statement.execute("insert into users values ('1', 'alice', 'alice@example.test', "
                    + "'2bb80d537b1da3e38bd30361aa855686bde0eacd7162fef6a25fe97bf527a25b')");
            statement.execute("insert into users values ('2', 'bob', 'bob@example.test', null)");
            statement.execute("insert into users values ('3', 'carol', 'carol@example.test', null)");
        }
        provider = new TestDataSourceProvider(dataSource);
        repository = new UserRepository(provider, configuration());
    }

    @After
    public void tearDown() throws SQLException {
        if (provider != null) {
            provider.close();
        }
        if (keeper != null) {
            keeper.close();
        }
    }

    @Test
    public void searchesApplyFiltersAndPaginationWithRealJdbc() {
        List<Map<String, String>> page = repository.findUsers(null, new PagingUtil.Pageable(1, 1));
        assertEquals(1, page.size());
        assertEquals("bob", page.get(0).get("username"));
        assertEquals(1, repository.findUsers("a%", new PagingUtil.Pageable(0, 10)).size());
        assertEquals(0, repository.findUsers(null, new PagingUtil.Pageable(10, 2)).size());
    }

    @Test
    public void zeroAndUnspecifiedLimitsFollowKeycloakContract() {
        assertTrue(repository.findUsers(null, new PagingUtil.Pageable(0, 0)).isEmpty());
        assertEquals(3, repository.findUsers(null, new PagingUtil.Pageable(-1, -1)).size());
        assertEquals("bob", repository.findUsers(null, new PagingUtil.Pageable(1, -1)).get(0).get("username"));
        assertEquals(2, repository.findUsers(null, new PagingUtil.Pageable(-1, 2)).size());
        assertTrue(repository.findUsers(null, new PagingUtil.Pageable(10, -1)).isEmpty());
        assertEquals(2, repository.findUsers("%", new PagingUtil.Pageable(1, -1)).size());
    }

    @Test
    public void zeroSizedPageDoesNotAcquireConnection() {
        javax.sql.DataSource source = mock(javax.sql.DataSource.class);
        try (TestDataSourceProvider unused = new TestDataSourceProvider(source)) {
            UserRepository emptyPage = new UserRepository(unused, configuration());
            assertTrue(emptyPage.findUsers(null, new PagingUtil.Pageable(0, 0)).isEmpty());
            verifyNoInteractions(source);
        }
    }

    @Test
    public void databaseFailureIsNotReportedAsMissingUser() throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.execute("drop table users");
        }
        DBUserStorageException failure = assertThrows(DBUserStorageException.class,
                () -> repository.findUserById("1"));
        assertTrue(failure.getCause() instanceof SQLException);
        assertThrows(DBUserStorageException.class, () -> repository.getUsersCount(null));
        assertThrows(DBUserStorageException.class, () -> repository.validateCredentials("alice", "secret"));
    }

    @Test
    public void missingDataSourceIsAnExplicitFailure() {
        try (TestDataSourceProvider missing = new TestDataSourceProvider(null)) {
            UserRepository unavailable = new UserRepository(missing, configuration());
            assertThrows(DBUserStorageException.class, () -> unavailable.findUserById("1"));
        }
    }

    @Test
    public void queryResourcesCloseWhenResultReadingFails() throws SQLException {
        javax.sql.DataSource source = mock(javax.sql.DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet results = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(results);
        when(results.next()).thenThrow(new SQLException("read failed"));
        try (TestDataSourceProvider failing = new TestDataSourceProvider(source)) {
            assertThrows(DBUserStorageException.class,
                    () -> new UserRepository(failing, configuration()).getUsersCount(null));
        }
        verify(results).close();
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    public void credentialsStillValidateAndCountsDoNotRequireUsers() {
        assertTrue(repository.validateCredentials("alice", "secret"));
        assertFalse(repository.validateCredentials("alice", "incorrect"));
        assertFalse(repository.validateCredentials("missing", "secret"));
        assertEquals(3, repository.getUsersCount(null));
        assertEquals(1, repository.getUsersCount("a%"));
        assertNull(repository.findUserById("missing"));
    }

    @Test
    public void bcryptValidationStillAcceptsOnlyMatchingPassword() throws SQLException {
        try (PreparedStatement statement = keeper.prepareStatement("update users set password_hash = ? where username = 'alice'")) {
            statement.setString(1, BCrypt.hashpw("secret", BCrypt.gensalt(4)));
            statement.executeUpdate();
        }
        QueryConfigurations configuration = spy(configuration());
        when(configuration.isBlowfish()).thenReturn(true);
        UserRepository bcryptRepository = new UserRepository(provider, configuration);
        assertTrue(bcryptRepository.validateCredentials("alice", "secret"));
        assertFalse(bcryptRepository.validateCredentials("alice", "incorrect"));
        assertFalse(bcryptRepository.validateCredentials("missing", "secret"));
    }
}
