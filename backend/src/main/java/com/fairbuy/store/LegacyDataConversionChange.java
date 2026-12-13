package com.fairbuy.store;

import liquibase.change.custom.CustomTaskChange;
import liquibase.database.Database;
import liquibase.exception.CustomChangeException;
import liquibase.exception.SetupException;
import liquibase.exception.ValidationErrors;
import liquibase.resource.ResourceAccessor;

/**
 * Liquibase changeset (after 003, before 004): converts pre-normalization
 * `shopping_sessions.data` JSONB rows into identity rows and caches the
 * converted sessions for the later baseline changeset. No-op on modern DBs.
 */
public class LegacyDataConversionChange implements CustomTaskChange {

  @Override
  public void execute(Database database) throws CustomChangeException {
    try {
      LegacyMigrator.convertLegacyData(LegacyMigrator.jdbcFor(database));
    } catch (RuntimeException e) {
      throw new CustomChangeException("Legacy JSONB session conversion failed", e);
    }
  }

  @Override public String getConfirmationMessage() { return null; }
  @Override public void setUp() throws SetupException { }
  @Override public void setFileOpener(ResourceAccessor resourceAccessor) { }
  @Override public ValidationErrors validate(Database database) { return new ValidationErrors(); }
}
