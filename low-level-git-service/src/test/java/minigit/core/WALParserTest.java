package minigit.core;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.model.Ref;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Edge cases for {@link WalParser} and startup recovery: repairable tails, trailing NUL
 * padding, fatal mid-file corruption, and preservation of the valid prefix.
 */
public class WALParserTest {

    private static final String HASH_A = "a".repeat(40);

    @TempDir
    Path tempDir;

    private Repository repo() {
        Repository repository = new Repository(tempDir);
        repository.initialize();
        return repository;
    }

    private String initialCommit(Repository repository) {
        String tree = repository.createTree(List.of());
        return repository.createInitialCommit(tree, "alice", "initial");
    }

    @Test
    public void unterminatedTailIsTruncatedAndCommittedPrefixSurvives() throws Exception {
        Repository repository = repo();
        String commit = initialCommit(repository);
        TransactionManager manager = repository.getTransactionManager();
        Path wal = manager.getWalPath();
        long validBytes = Files.size(wal);

        String completeBegin = "BEGIN tx-tail\n";
        Files.writeString(wal, completeBegin + "WRITE_OBJECT tx-tail " + HASH_A,
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        WalParser.ParsedWal parsed = WalParser.parse(wal, true);
        assertNotNull(parsed.tailCorruption(), "partial WRITE_OBJECT must be detected");
        assertEquals(validBytes + completeBegin.getBytes(StandardCharsets.UTF_8).length,
                Files.size(wal), "truncation must stop after the complete BEGIN record");
        assertEquals(1, parsed.pendingTransactions().size());
        assertTrue(parsed.pendingTransactions().get(0).rollbackRecords().isEmpty(),
                "the partial WRITE_OBJECT must not be replayed");

        TransactionManager fresh = new TransactionManager(tempDir,
                repository.getObjectStore(), repository.getRefManager());
        assertEquals(1, fresh.recover());
        assertEquals(0, Files.size(wal), "resolved WAL must be cleared");
        assertEquals(commit, repository.getRefManager().getCurrentCommit());
    }

    @Test
    public void trailingNulPaddingIsRemovedWithoutLosingCommittedRecords() throws Exception {
        Repository repository = repo();
        String commit = initialCommit(repository);
        TransactionManager manager = repository.getTransactionManager();
        Path wal = manager.getWalPath();
        long validBytes = Files.size(wal);

        Files.write(wal, new byte[]{0, 0, 0, 0}, StandardOpenOption.APPEND);

        WalParser.ParsedWal parsed = WalParser.parse(wal, true);
        assertNotNull(parsed.tailCorruption(), "trailing NUL bytes must be recognized");
        assertEquals(validBytes, Files.size(wal),
                "only the NUL padding may be discarded, not the committed prefix");
        assertEquals(0, parsed.pendingTransactions().size());
        assertEquals(1, parsed.committedTransactions());

        TransactionManager fresh = new TransactionManager(tempDir,
                repository.getObjectStore(), repository.getRefManager());
        assertEquals(0, fresh.recover());
        assertEquals(0, Files.size(wal));
        assertEquals(commit, repository.getRefManager().getCurrentCommit());
    }

    @Test
    public void partialCommitTailIsNotTreatedAsSuccessBarrier() throws Exception {
        Repository repository = repo();
        ObjectStore store = repository.getObjectStore();
        RefManager refs = repository.getRefManager();
        TransactionManager manager = repository.getTransactionManager();
        Path wal = manager.getWalPath();

        refs.storeRef(Ref.direct("heads/partial", HASH_A));
        GitObject blob = new GitObject(ObjectType.BLOB, "partial-commit".getBytes());
        try (TransactionManager.Transaction tx = manager.begin()) {
            tx.logWriteObject(blob.getHash());
            store.store(blob);
            tx.logUpdateRef("heads/partial", HASH_A, blob.getHash());
            refs.updateRefIfCurrent("heads/partial", HASH_A, blob.getHash());
            tx.commit();
        }

        // Simulate death after writing the COMMIT bytes but before the terminating newline:
        // the record is not durable, so recovery must roll the transaction back.
        try (FileChannel channel = FileChannel.open(wal, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 1);
        }

        TransactionManager fresh = new TransactionManager(tempDir, store, refs);
        assertEquals(1, fresh.recover());
        assertEquals(HASH_A, refs.resolveRef("heads/partial"));
        assertFalse(store.exists(blob.getHash()), "failed transaction's object must be pruned");
        assertEquals(0, Files.size(wal));
    }

    @Test
    public void invalidFinalRecordIsTreatedAsRepairableTail() throws Exception {
        Repository repository = repo();
        String commit = initialCommit(repository);
        TransactionManager manager = repository.getTransactionManager();
        Path wal = manager.getWalPath();
        long validBytes = Files.size(wal);

        Files.writeString(wal, "BOGUS tx-tail\n",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        WalParser.ParsedWal parsed = WalParser.parse(wal, true);
        assertNotNull(parsed.tailCorruption());
        assertTrue(parsed.tailCorruption().reason().contains("unknown command"));
        assertEquals(validBytes, Files.size(wal));
        assertEquals(0, parsed.pendingTransactions().size());

        TransactionManager fresh = new TransactionManager(tempDir,
                repository.getObjectStore(), repository.getRefManager());
        assertEquals(0, fresh.recover());
        assertEquals(commit, repository.getRefManager().getCurrentCommit());
    }

    @Test
    public void middleCorruptionThrowsAndPreventsRepositoryInitialization() throws Exception {
        repo();
        Path wal = tempDir.resolve(".mini-git/transactions/wal.log");
        String corrupt = "BEGIN tx-bad\n"
                + "WRITE_OBJECT tx-bad " + HASH_A + "\n"
                + "BOGUS tx-bad\n"
                + "COMMIT tx-bad\n";
        Files.writeString(wal, corrupt, StandardCharsets.UTF_8);

        Repository fresh = new Repository(tempDir);
        WALCorruptedException error = assertThrows(WALCorruptedException.class,
                fresh::initialize, "middle-of-log corruption must abort initialization");
        assertTrue(error.getMessage().contains("line 3"), error.getMessage());
        assertTrue(error.getMessage().contains("BOGUS"), error.getMessage());
        assertEquals(corrupt, Files.readString(wal, StandardCharsets.UTF_8),
                "fatal corruption must not be silently truncated");
    }

    @Test
    public void malformedArityInTheMiddleIsFatalWithLineDiagnostics() throws Exception {
        repo();
        Path wal = tempDir.resolve(".mini-git/transactions/wal.log");
        String corrupt = "BEGIN tx-a\n"
                + "WRITE_OBJECT tx-a " + HASH_A + " extra\n"
                + "COMMIT tx-a\n";
        Files.writeString(wal, corrupt, StandardCharsets.UTF_8);

        Repository fresh = new Repository(tempDir);
        WALCorruptedException error = assertThrows(WALCorruptedException.class,
                () -> fresh.getTransactionManager().recover());
        assertTrue(error.getMessage().contains("line 2"), error.getMessage());
        assertTrue(error.getMessage().contains("WRITE_OBJECT expects 3 fields, got 4"),
                error.getMessage());
        assertEquals(corrupt, Files.readString(wal, StandardCharsets.UTF_8));
    }

    @Test
    public void nulBytesInTheMiddleAreFatalEvenWhenSurroundedByValidRecords() throws Exception {
        Repository repository = repo();
        initialCommit(repository);
        Path wal = repository.getTransactionManager().getWalPath();
        String prefix = Files.readString(wal, StandardCharsets.UTF_8);
        String corrupt = prefix + "\0\0\nBEGIN tx-after\nCOMMIT tx-after\n";
        Files.writeString(wal, corrupt, StandardCharsets.UTF_8);

        Repository fresh = new Repository(tempDir);
        WALCorruptedException error = assertThrows(WALCorruptedException.class,
                () -> fresh.getTransactionManager().recover());
        assertTrue(error.getMessage().contains("NUL byte"), error.getMessage());
        assertEquals(corrupt, Files.readString(wal, StandardCharsets.UTF_8),
                "NUL bytes before later records are not just EOF padding");
    }
}
