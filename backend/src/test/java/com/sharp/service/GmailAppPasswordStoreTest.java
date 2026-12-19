package com.sharp.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class GmailAppPasswordStoreTest {
    private static final String OWNER = "alice";
    private static final long ACCOUNT = 17;
    private static final String EMAIL = "alice@example.com";
    private static final String PASSWORD = "synthetic1234567";

    @TempDir
    Path tempDir;

    private Path directory;
    private GmailAppPasswordStore store;

    @BeforeEach
    void setUp() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        directory = tempDir.resolve("bindings");
        store = new GmailAppPasswordStore(directory);
    }

    @Test
    void recoversOwnerScopedEncryptedBindingAfterRestart() throws IOException {
        store.save(OWNER, ACCOUNT, EMAIL, PASSWORD);
        GmailAppPasswordStore restarted = new GmailAppPasswordStore(directory);
        var binding = restarted.load(OWNER, ACCOUNT).orElseThrow();
        assertEquals(EMAIL, binding.email());
        assertEquals(PASSWORD, binding.password());
        assertTrue(restarted.load("bob", ACCOUNT).isEmpty());
        assertTrue(restarted.load(OWNER, ACCOUNT + 1).isEmpty());

        Path record = bindingFiles().get(0);
        String bytes = Files.readString(record, StandardCharsets.ISO_8859_1);
        assertFalse(bytes.contains(EMAIL));
        assertFalse(bytes.contains(PASSWORD));
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(directory));
        for (Path path : List.of(record, directory.resolve("key.bin"), directory.resolve(".lock"))) {
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path));
        }

        restarted.delete(OWNER, ACCOUNT);
        assertTrue(store.load(OWNER, ACCOUNT).isEmpty());
    }

    @Test
    void aPreviousRevisionCannotInvalidateAnIdenticalRebind() {
        var first = store.save(OWNER, ACCOUNT, EMAIL, PASSWORD);
        GmailAppPasswordStore restarted = new GmailAppPasswordStore(directory);
        var second = restarted.save(OWNER, ACCOUNT, EMAIL, PASSWORD);
        assertNotEquals(first.revision(), second.revision());
        assertFalse(store.isCurrent(OWNER, ACCOUNT, first));
        assertFalse(store.delete(OWNER, ACCOUNT, first));
        assertTrue(store.isCurrent(OWNER, ACCOUNT, second));
        assertTrue(store.delete(OWNER, ACCOUNT, second));
        assertTrue(restarted.load(OWNER, ACCOUNT).isEmpty());
    }

    @Test
    void rejectsARecordCopiedToASeparateAccountAndRejectsOverwritingIt() throws IOException {
        store.save(OWNER, ACCOUNT, EMAIL, PASSWORD);
        Path aliceRecord = bindingFiles().get(0);
        store.save("bob", ACCOUNT, EMAIL, PASSWORD);
        Path bobRecord = bindingFiles().stream().filter(path -> !path.equals(aliceRecord)).findFirst().orElseThrow();
        byte[] copiedRecord = Files.readAllBytes(aliceRecord);
        Files.write(bobRecord, copiedRecord);

        assertThrows(IllegalStateException.class, () -> store.load("bob", ACCOUNT));
        assertThrows(IllegalStateException.class, () -> store.save("bob", ACCOUNT, EMAIL, PASSWORD));
        assertArrayEquals(copiedRecord, Files.readAllBytes(bobRecord));
        assertTrue(store.load(OWNER, ACCOUNT).isPresent());
    }

    @Test
    void missingKeyCannotBeReplacedWhileBindingsExist() throws IOException {
        store.save(OWNER, ACCOUNT, EMAIL, PASSWORD);
        Files.delete(directory.resolve("key.bin"));
        GmailAppPasswordStore restarted = new GmailAppPasswordStore(directory);

        assertThrows(IllegalStateException.class, () -> restarted.load(OWNER, ACCOUNT));
        assertThrows(IllegalStateException.class, () -> restarted.save("bob", ACCOUNT, EMAIL, PASSWORD));
        assertFalse(Files.exists(directory.resolve("key.bin")));
        assertEquals(1, bindingFiles().size());
    }

    private List<Path> bindingFiles() throws IOException {
        try (var paths = Files.list(directory)) {
            return paths.filter(path -> path.getFileName().toString().endsWith(".binding")).toList();
        }
    }
}
