package com.sharp.service;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** 本地 Gmail 绑定存储。每条记录使用账号归属做 AES-GCM 附加认证。 */
@Component
public class GmailAppPasswordStore {
    private static final byte FORMAT_VERSION = 1;
    private static final int NONCE_LENGTH = 12;
    private static final int KEY_LENGTH = 32;
    private static final int MAX_RECORD_SIZE = 4096;
    private static final Object JVM_LOCK = new Object();
    private static final Set<PosixFilePermission> DIRECTORY_PERMISSIONS = PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> FILE_PERMISSIONS = PosixFilePermissions.fromString("rw-------");

    private final Path directory;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public GmailAppPasswordStore(@Value("${gmail-app-password.store-dir:./.sharp-data/gmail}") String directory) {
        this(Path.of(directory));
    }

    GmailAppPasswordStore(Path directory) {
        this.directory = directory.toAbsolutePath().normalize();
    }

    public Optional<Binding> load(String username, long accountId) {
        return withStore(() -> Optional.ofNullable(readBinding(identity(username, accountId))));
    }

    public Binding save(String username, long accountId, String email, String password) {
        return withStore(() -> {
            byte[] identity = identity(username, accountId);
            readBinding(identity);
            byte[] nonce = new byte[NONCE_LENGTH];
            random.nextBytes(nonce);
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, readKey(true), identity, nonce);
            byte[] plaintext = encodeBinding(email, password);
            try {
                byte[] ciphertext = cipher.doFinal(plaintext);
                byte[] record = ByteBuffer.allocate(1 + nonce.length + ciphertext.length)
                        .put(FORMAT_VERSION).put(nonce).put(ciphertext).array();
                if (record.length > MAX_RECORD_SIZE) {
                    throw new IllegalStateException("Gmail 绑定存储文件大小无效");
                }
                String revision = digest(record);
                writeAtomically(recordPath(identity), record);
                return new Binding(email, password, revision);
            } finally {
                Arrays.fill(plaintext, (byte) 0);
            }
        });
    }

    public boolean isCurrent(String username, long accountId, Binding expected) {
        return load(username, accountId).filter(binding -> binding.revision.equals(expected.revision)).isPresent();
    }

    public void delete(String username, long accountId) {
        withStore(() -> removeRecord(identity(username, accountId)));
    }

    public boolean delete(String username, long accountId, Binding expected) {
        return withStore(() -> {
            byte[] identity = identity(username, accountId);
            Binding binding = readBinding(identity);
            return binding != null && binding.revision.equals(expected.revision) && removeRecord(identity);
        });
    }

    private Binding readBinding(byte[] identity) throws IOException, GeneralSecurityException {
        Path path = recordPath(identity);
        if (Files.notExists(path, NOFOLLOW_LINKS)) {
            return null;
        }
        byte[] record = readPrivateFile(path, MAX_RECORD_SIZE);
        if (record.length < 1 + NONCE_LENGTH + 16 || record[0] != FORMAT_VERSION) {
            throw new IllegalStateException("Gmail 绑定文件格式无效");
        }
        byte[] nonce = Arrays.copyOfRange(record, 1, 1 + NONCE_LENGTH);
        Cipher cipher = cipher(Cipher.DECRYPT_MODE, readKey(false), identity, nonce);
        byte[] plaintext = cipher.doFinal(record, 1 + NONCE_LENGTH, record.length - 1 - NONCE_LENGTH);
        try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(plaintext))) {
            String email = input.readUTF();
            String password = input.readUTF();
            if (input.read() != -1) {
                throw new IllegalStateException("Gmail 绑定文件格式无效");
            }
            return new Binding(email, password, digest(record));
        } finally {
            Arrays.fill(plaintext, (byte) 0);
        }
    }

    private SecretKey readKey(boolean create) throws IOException {
        Path keyPath = directory.resolve("key.bin");
        byte[] key;
        if (Files.notExists(keyPath, NOFOLLOW_LINKS)) {
            try (DirectoryStream<Path> records = Files.newDirectoryStream(directory, "*.binding")) {
                if (!create || records.iterator().hasNext()) {
                    throw new IllegalStateException("Gmail 绑定存储密钥缺失，请恢复原密钥");
                }
            }
            key = new byte[KEY_LENGTH];
            random.nextBytes(key);
            writeAtomically(keyPath, key);
        } else {
            key = readPrivateFile(keyPath, KEY_LENGTH);
        }
        try {
            if (key.length != KEY_LENGTH) {
                throw new IllegalStateException("Gmail 绑定存储密钥格式无效");
            }
            return new SecretKeySpec(key, "AES");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private <T> T withStore(StoreOperation<T> operation) {
        // JVM 锁防止同进程重叠文件锁，系统文件锁串行化同目录的后端实例。
        synchronized (JVM_LOCK) {
            try {
                Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(DIRECTORY_PERMISSIONS));
                PosixFileAttributes directoryAttributes = Files.readAttributes(directory, PosixFileAttributes.class, NOFOLLOW_LINKS);
                if (!directoryAttributes.isDirectory() || !directoryAttributes.permissions().equals(DIRECTORY_PERMISSIONS)) {
                    throw new IllegalStateException("Gmail 绑定存储目录权限必须为 0700");
                }
                Path lockPath = directory.resolve(".lock");
                try (FileChannel channel = FileChannel.open(lockPath, Set.of(CREATE, READ, WRITE, NOFOLLOW_LINKS),
                        PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
                     FileLock ignored = channel.lock()) {
                    checkPrivateFile(lockPath);
                    return operation.run();
                }
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Gmail 绑定文件认证失败，请检查存储文件和密钥", e);
            } catch (IOException | UnsupportedOperationException e) {
                throw new IllegalStateException("无法访问 Gmail 绑定存储，请检查目录和文件权限", e);
            }
        }
    }

    private byte[] readPrivateFile(Path path, int maxBytes) throws IOException {
        checkPrivateFile(path);
        try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(maxBytes + 1);
            if (data.length > maxBytes) {
                throw new IllegalStateException("Gmail 绑定存储文件大小无效");
            }
            return data;
        }
    }

    private static void checkPrivateFile(Path path) throws IOException {
        PosixFileAttributes attributes = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
        if (!attributes.isRegularFile() || !attributes.permissions().equals(FILE_PERMISSIONS)) {
            throw new IllegalStateException("Gmail 绑定存储文件必须为普通文件且权限为 0600");
        }
    }

    private void writeAtomically(Path path, byte[] data) throws IOException {
        Path temporary = Files.createTempFile(directory, ".write-", ".tmp",
                PosixFilePermissions.asFileAttribute(FILE_PERMISSIONS));
        try {
            try (FileChannel output = FileChannel.open(temporary, WRITE, NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(data);
                while (buffer.hasRemaining()) {
                    output.write(buffer);
                }
                output.force(true);
            }
            Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING);
            syncDirectory();
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private boolean removeRecord(byte[] identity) throws IOException, GeneralSecurityException {
        if (!Files.deleteIfExists(recordPath(identity))) {
            return false;
        }
        syncDirectory();
        return true;
    }

    private void syncDirectory() throws IOException {
        try (FileChannel channel = FileChannel.open(directory, READ, NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    private Path recordPath(byte[] identity) throws GeneralSecurityException {
        return directory.resolve(digest(identity) + ".binding");
    }

    private static byte[] identity(String username, long accountId) {
        byte[] user = username.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(1 + Long.BYTES + user.length).put(FORMAT_VERSION).putLong(accountId).put(user).array();
    }

    private static byte[] encodeBinding(String email, String password) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream output = new DataOutputStream(buffer)) {
            output.writeUTF(email);
            output.writeUTF(password);
        }
        return buffer.toByteArray();
    }

    private static Cipher cipher(int mode, SecretKey key, byte[] identity, byte[] nonce) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, nonce));
        cipher.updateAAD(identity);
        return cipher;
    }

    private static String digest(byte[] data) throws GeneralSecurityException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    @FunctionalInterface
    private interface StoreOperation<T> {
        T run() throws IOException, GeneralSecurityException;
    }

    public static final class Binding {
        private final String email;
        private final String password;
        private final String revision;

        private Binding(String email, String password, String revision) {
            this.email = email;
            this.password = password;
            this.revision = revision;
        }

        public String email() {
            return email;
        }

        public String password() {
            return password;
        }

        public String revision() {
            return revision;
        }
    }
}
