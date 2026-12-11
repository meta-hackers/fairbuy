package com.fairbuy.store;

import liquibase.change.custom.CustomTaskChange;
import liquibase.database.Database;
import liquibase.exception.CustomChangeException;
import liquibase.exception.SetupException;
import liquibase.exception.ValidationErrors;
import liquibase.resource.ResourceAccessor;

/**
 * Liquibase changeset (last): drops the legacy `shopping_sessions.data`
 * column once baselines exist. Runs after the baseline changeset so a
 * failure in between can still recover sessions from the JSON column.
 */
public class DropLegacyDataColumnChange implements CustomTaskChange {

  @Override
  public void execute(Database database) throws CustomChangeException {
    try {
      LegacyMigrator.dropLegacyDataColumn(LegacyMigrator.jdbcFor(database));
    } catch (RuntimeException e) {
      throw new CustomChangeException("Dropping legacy data column failed", e);
    }
  }

  @Override public String getConfirmationMessage() { return null; }
  @Override public void setUp() throws SetupException { }
  @Override public void setFileOpener(ResourceAccessor resourceAccessor) { }
  @Override public ValidationErrors validate(Database database) { return new ValidationErrors(); }
}
