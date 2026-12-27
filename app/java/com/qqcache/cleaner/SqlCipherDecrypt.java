package com.qqcache.cleaner;

import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Streaming decryptor for QQ NT SQLCipher 4 databases (custom 1024-byte header stripped) plus optional WAL.
 * Supports zero-copy decryption directly from an InputStream (e.g. root `cat`), halving peak disk usage.
 */
final class SqlCipherDecrypt {
    static final int HEADER = 1024, PAGE = 4096, IV = 16, HMAC = 20, RESERVE = 48;

    static String readRand(File rawFile) throws Exception {
        byte[] head = new byte[HEADER + 64];
        int got = 0;
        try (FileInputStream in = new FileInputStream(rawFile)) {
            while (got < head.length) {
                int n = in.read(head, got, head.length - got);
                if (n <= 0) break;
                got += n;
            }
        }
        return readRand(got == head.length ? head : Arrays.copyOf(head, got));
    }

    static String readRand(byte[] raw) {
        if (raw == null || raw.length < 24) return null;
        int idx = -1;
        for (int i = 0; i < Math.min(raw.length - 8, 200); i++) {
            if (raw[i] == 'Q' && raw[i + 1] == 'Q' && raw[i + 2] == '_' && raw[i + 3] == 'N' && raw[i + 4] == 'T'
                    && raw[i + 5] == ' ' && raw[i + 6] == 'D' && raw[i + 7] == 'B') { idx = i; break; }
        }
        if (idx < 0 || idx + 12 > raw.length) return null;
        int len = (raw[idx + 8] & 0xff) | ((raw[idx + 9] & 0xff) << 8) | ((raw[idx + 10] & 0xff) << 16) | ((raw[idx + 11] & 0xff) << 24);
        if (len <= 0 || idx + 12 + len > raw.length) return null;
        byte[] pb = Arrays.copyOfRange(raw, idx + 12, idx + 12 + len);
        Map<Integer, List<ProtoReader.Field>> m = ProtoReader.byNum(ProtoReader.parse(pb));
        return ProtoReader.str(m, 2, null);
    }

    private static byte[] pbkdf2(byte[] pass, byte[] salt, int iter, int dkLen) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(pass, "HmacSHA512"));
        int hLen = 64;
        int blocks = (dkLen + hLen - 1) / hLen;
        byte[] out = new byte[blocks * hLen];
        for (int b = 1; b <= blocks; b++) {
            byte[] sb = new byte[salt.length + 4];
            System.arraycopy(salt, 0, sb, 0, salt.length);
            sb[salt.length] = (byte) (b >> 24); sb[salt.length + 1] = (byte) (b >> 16);
            sb[salt.length + 2] = (byte) (b >> 8); sb[salt.length + 3] = (byte) b;
            byte[] u = mac.doFinal(sb);
            byte[] t = u.clone();
            for (int i = 1; i < iter; i++) {
                u = mac.doFinal(u);
                for (int j = 0; j < hLen; j++) t[j] ^= u[j];
            }
            System.arraycopy(t, 0, out, (b - 1) * hLen, hLen);
        }
        return Arrays.copyOf(out, dkLen);
    }

    static final class Keys {
        byte[] enc, hmac, salt;
        SecretKeySpec aesSpec;
        Mac hmacSha1;
        Cipher aesCipher;
    }

    static Keys deriveKeys(byte[] pass, byte[] salt) throws Exception {
        Keys k = new Keys(); k.salt = salt;
        k.enc = pbkdf2(pass, salt, 4000, 32);
        byte[] ms = new byte[salt.length];
        for (int i = 0; i < salt.length; i++) ms[i] = (byte) (salt[i] ^ 0x3a);
        k.hmac = pbkdf2(k.enc, ms, 2, 32);
        k.aesSpec = new SecretKeySpec(k.enc, "AES");
        k.hmacSha1 = Mac.getInstance("HmacSHA1");
        k.hmacSha1.init(new SecretKeySpec(k.hmac, "HmacSHA1"));
        k.aesCipher = Cipher.getInstance("AES/CBC/NoPadding");
        return k;
    }

    private static final byte[] SQLITE_HDR = "SQLite format 3\0".getBytes(StandardCharsets.US_ASCII);

    static void decryptPage(byte[] raw, int pgno, Keys k, byte[] outPage, byte[] pgBuf) throws Exception {
        int off = (pgno == 1) ? 16 : 0;
        int size = PAGE - off - RESERVE;
        pgBuf[0] = (byte) pgno; pgBuf[1] = (byte) (pgno >> 8);
        pgBuf[2] = (byte) (pgno >> 16); pgBuf[3] = (byte) (pgno >> 24);
        k.hmacSha1.reset();
        k.hmacSha1.update(raw, off, size + IV);
        k.hmacSha1.update(pgBuf, 0, 4);
        byte[] calc = k.hmacSha1.doFinal();
        int macOff = off + size + IV;
        int diff = 0;
        for (int i = 0; i < HMAC; i++) diff |= (calc[i] ^ raw[macOff + i]);
        if (diff != 0) throw new SecurityException("HMAC mismatch page " + pgno);
        k.aesCipher.init(Cipher.DECRYPT_MODE, k.aesSpec, new IvParameterSpec(raw, off + size, IV));
        Arrays.fill(outPage, (byte) 0);
        if (pgno == 1) System.arraycopy(SQLITE_HDR, 0, outPage, 0, 16);
        k.aesCipher.doFinal(raw, off, size, outPage, off);
    }

    private static int readFully(InputStream in, byte[] buf, int len) throws Exception {
        int got = 0;
        while (got < len) {
            int n = in.read(buf, got, len - got);
            if (n < 0) return got;
            got += n;
        }
        return got;
    }

    /** Callback that maps the 1024-byte QQ_NT DB header rand string to the ASCII SQLCipher password bytes. */
    interface KeyProvider {
        byte[] passwordForRand(String rand) throws Exception;
    }

    /**
     * Zero-copy streaming decrypt directly from an InputStream (no encrypted copy on disk).
     * Returns derived Keys so an optional WAL file can be applied afterwards.
     */
    static Keys decryptStream(InputStream rawIn, File outFile, KeyProvider keyProvider) throws Exception {
        byte[] header = new byte[HEADER];
        if (readFully(rawIn, header, HEADER) < HEADER) throw new IllegalArgumentException("file too small (header)");
        String rand = readRand(header);
        if (rand == null) throw new RuntimeException("无法读取数据库头部随机串");
        byte[] pass = keyProvider.passwordForRand(rand);

        byte[] pageIn = new byte[PAGE];
        byte[] pageOut = new byte[PAGE];
        byte[] pgBuf = new byte[4];
        if (readFully(rawIn, pageIn, PAGE) < PAGE) throw new IllegalArgumentException("file too small (page 1)");
        byte[] salt = Arrays.copyOf(pageIn, 16);
        Keys keys = deriveKeys(pass, salt);

        try (RandomAccessFile out = new RandomAccessFile(outFile, "rw")) {
            out.setLength(0);
            int pgno = 1;
            decryptPage(pageIn, pgno, keys, pageOut, pgBuf);
            out.write(pageOut);
            while (true) {
                int got = readFully(rawIn, pageIn, PAGE);
                if (got == 0) break;
                if (got < PAGE) break; // ignore trailing partial bytes
                pgno++;
                decryptPage(pageIn, pgno, keys, pageOut, pgBuf);
                out.write(pageOut);
            }
            // Force rollback journal mode (1, 1) so SQLite opens plain DB cleanly without WAL
            out.seek(18);
            out.writeByte(1);
            out.writeByte(1);
        }
        return keys;
    }

    /** Apply committed frames from a WAL file onto an already-decrypted SQLite DB file. */
    static void applyWal(File walFile, File outFile, Keys keys) {
        if (walFile == null || !walFile.exists() || walFile.length() < 32 || keys == null) return;
        try (RandomAccessFile wal = new RandomAccessFile(walFile, "r");
             RandomAccessFile out = new RandomAccessFile(outFile, "rw")) {
            byte[] wh = new byte[32];
            wal.readFully(wh);
            ByteBuffer wb = ByteBuffer.wrap(wh).order(ByteOrder.BIG_ENDIAN);
            long magic = wb.getInt(0) & 0xffffffffL;
            if (magic != 0x377f0682L && magic != 0x377f0683L) return;
            int pageSize = wb.getInt(8);
            if (pageSize != PAGE) return;
            int hs1 = wb.getInt(16), hs2 = wb.getInt(20);
            long frameSize = 24L + pageSize;
            long totalFrames = (wal.length() - 32L) / frameSize;
            byte[] fh = new byte[24];
            ByteBuffer fb = ByteBuffer.wrap(fh).order(ByteOrder.BIG_ENDIAN);
            long lastCommitFrame = -1;
            int committedPages = (int) (out.length() / PAGE);
            for (long f = 0; f < totalFrames; f++) {
                wal.seek(32L + f * frameSize);
                wal.readFully(fh);
                int pgno = fb.getInt(0);
                int dbSize = fb.getInt(4);
                int fs1 = fb.getInt(8), fs2 = fb.getInt(12);
                if (pgno <= 0 || fs1 != hs1 || fs2 != hs2) break;
                if (dbSize > 0) { lastCommitFrame = f; committedPages = dbSize; }
            }
            if (lastCommitFrame >= 0) {
                byte[] pageIn = new byte[PAGE];
                byte[] pageOut = new byte[PAGE];
                byte[] pgBuf = new byte[4];
                for (long f = 0; f <= lastCommitFrame; f++) {
                    wal.seek(32L + f * frameSize);
                    wal.readFully(fh);
                    int pgno = fb.getInt(0);
                    wal.readFully(pageIn);
                    decryptPage(pageIn, pgno, keys, pageOut, pgBuf);
                    out.seek((long) (pgno - 1) * PAGE);
                    out.write(pageOut);
                }
                out.setLength((long) committedPages * PAGE);
                if (committedPages > 0) {
                    out.seek(18);
                    out.writeByte(1);
                    out.writeByte(1);
                }
            }
        } catch (Exception ignored) { /* fall back to base DB snapshot */ }
    }

    /** Convenience file-based decrypt (kept for tests & backwards compatibility). */
    static void decrypt(File rawFile, File walFile, File outFile, final byte[] pass) throws Exception {
        Keys keys;
        try (FileInputStream in = new FileInputStream(rawFile)) {
            keys = decryptStream(in, outFile, rand -> pass);
        }
        applyWal(walFile, outFile, keys);
    }
}
