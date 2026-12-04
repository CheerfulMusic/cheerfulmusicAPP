package com.qingfeng.music.server.payment;

import com.qingfeng.music.server.v76.V76MySqlTestTarget;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

/** MySQL credit tests against only this run's activated fenced V76 execution schema. */
@EnabledIfSystemProperty(named = "qf.v76.writer-tests.enabled", matches = "true")
class V76CreditAccountMySqlTest extends CreditAccountMySqlTest {
    @Autowired private JdbcTemplate fencedDb;

    /** V76 intentionally rejects legacy direct ledger writes; preserve the rollback checks through the fenced service. */
    @Override
    @Test
    void legacyBalanceInitializesOnceAndBothBalanceAndLedgerRollBack() {
        String owner = owner();
        String legacyReference = key();
        DataAccessException rejected = assertThrows(DataAccessException.class, () -> fencedDb.update(
                "INSERT INTO credit_ledger(entry_type,reference_id,owner_id,amount,created_at) VALUES('CREDIT',?,?,70,CURRENT_TIMESTAMP)",
                legacyReference, owner));
        SQLException sql = null;
        for (Throwable cause = rejected; cause != null; cause = cause.getCause())
            if (cause instanceof SQLException candidate) { sql = candidate; break; }
        assertNotNull(sql, "legacy writer rejection must retain the originating SQL exception");
        assertEquals("45000", sql.getSQLState());
        assertEquals(1644, sql.getErrorCode());
        assertTrue(sql.getMessage().contains("OLD_CREDIT_WRITER_FENCED"));
        assertEquals(0, fencedDb.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE reference_id=?", Integer.class, legacyReference));
        assertEquals(0, fencedDb.queryForObject("SELECT COUNT(*) FROM credit_account WHERE owner_id=?", Integer.class, owner));

        credits.credit(owner, 70, key());
        assertEquals(70, credits.balance(owner));
        credits.debit(owner, 20, key());
        assertEquals(50, credits.balance(owner));
        String rollback = key();
        assertThrows(IllegalStateException.class, () -> new TransactionTemplate(manager).executeWithoutResult(t -> {
            credits.credit(owner, 30, rollback);
            throw new IllegalStateException();
        }));
        assertEquals(50, credits.balance(owner));
        assertEquals(0, fencedDb.queryForObject("SELECT COUNT(*) FROM credit_ledger WHERE reference_id=?", Integer.class, rollback));
    }

    @DynamicPropertySource
    static void v76Target(DynamicPropertyRegistry registry) {
        V76MySqlTestTarget.registerWriterProperties(registry, "execution");
    }
}
