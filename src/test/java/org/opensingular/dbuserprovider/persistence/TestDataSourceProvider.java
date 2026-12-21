package org.opensingular.dbuserprovider.persistence;

import javax.sql.DataSource;
import java.util.Optional;

public class TestDataSourceProvider extends DataSourceProvider {
    private final DataSource dataSource;

    public TestDataSourceProvider(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public synchronized Optional<DataSource> getDataSource() {
        return Optional.ofNullable(dataSource);
    }
}
