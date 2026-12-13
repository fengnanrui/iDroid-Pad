// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

import static android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME;
import static android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID;

/** Imports a verified cache from a local folder selected through Android's document picker. */
final class FirmwareBackup {
    static final long TOTAL = Device.TABLET.downloadTotal() + Device.TABLET_TREE_BYTES - Device.TABLET.sizes[0];

    private FirmwareBackup() { }

    static void copy(Context context, Uri folder, File staging, BooleanSupplier stopped,
                     LongConsumer progress) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        Map<String, Uri> documents = new HashMap<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(folder,
                DocumentsContract.getTreeDocumentId(folder));
        try (Cursor cursor = resolver.query(children, new String[] {
                COLUMN_DOCUMENT_ID, COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor == null) throw new IOException("Cannot read the firmware backup folder");
            while (cursor.moveToNext()) {
                documents.put(cursor.getString(1), DocumentsContract.buildDocumentUriUsingTree(folder,
                        cursor.getString(0)));
            }
        }
        Map<String, String> checksums = checksums(resolver, documents.get("SHA256SUMS"));
        if (!staging.mkdir()) throw new IOException("Cannot create temporary firmware folder");
        byte[] buffer = new byte[1024 * 1024];
        long base = 0;
        for (int i = 0; i < Device.TABLET.members.length; i++) {
            String member = Device.TABLET.members[i];
            String name = member.substring(member.lastIndexOf('/') + 1);
            long size = i == 0 ? Device.TABLET_TREE_BYTES : Device.TABLET.sizes[i];
            if (name.endsWith(".aea")) copyFile(resolver, documents, checksums, staging,
                    name + ".key", -1, buffer, stopped, n -> { });
            final long completed = base;
            copyFile(resolver, documents, checksums, staging, name, size, buffer, stopped,
                    n -> progress.accept(completed + n));
            base += size;
        }
    }

    private static Map<String, String> checksums(ContentResolver resolver, Uri uri) throws IOException {
        byte[] bytes = new byte[4096];
        int length = 0;
        try (InputStream in = open(resolver, uri, "SHA256SUMS")) {
            while (length < bytes.length) {
                int n = in.read(bytes, length, bytes.length - length);
                if (n < 0) break;
                length += n;
            }
        }
        if (length == bytes.length) throw new IOException("Invalid SHA256SUMS");
        Map<String, String> checksums = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(bytes, 0, length), StandardCharsets.US_ASCII))) {
            for (String line; (line = reader.readLine()) != null; ) {
                String[] parts = line.trim().split("\\s+", 2);
                if (parts.length != 2 || !parts[0].matches("[a-fA-F0-9]{64}")
                        || checksums.put(parts[1], parts[0].toLowerCase(Locale.ROOT)) != null)
                    throw new IOException("Invalid SHA256SUMS");
            }
        }
        return checksums;
    }

    private static void copyFile(ContentResolver resolver, Map<String, Uri> documents,
                                 Map<String, String> checksums, File staging, String name, long size,
                                 byte[] buffer, BooleanSupplier stopped, LongConsumer progress) throws IOException {
        String expected = checksums.get(name);
        if (expected == null) throw new IOException("Missing checksum for " + name);
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        long copied = 0;
        long limit = size >= 0 ? size : 64 * 1024;
        try (InputStream in = open(resolver, documents.get(name), name);
             FileOutputStream out = new FileOutputStream(new File(staging, name))) {
            while (!stopped.getAsBoolean()) {
                int n = in.read(buffer);
                if (n < 0) break;
                copied += n;
                if (copied > limit) throw new IOException("Unexpected size for " + name);
                out.write(buffer, 0, n);
                digest.update(buffer, 0, n);
                progress.accept(copied);
            }
        }
        if (stopped.getAsBoolean()) throw new IOException("Firmware restore cancelled");
        if (copied == 0 || (size >= 0 && copied != size))
            throw new IOException("Incomplete firmware backup file " + name);
        StringBuilder actual = new StringBuilder(64);
        for (byte b : digest.digest()) actual.append(String.format(Locale.ROOT, "%02x", b));
        if (!expected.contentEquals(actual)) throw new IOException("Checksum mismatch for " + name);
    }

    private static InputStream open(ContentResolver resolver, Uri uri, String name) throws IOException {
        if (uri == null) throw new IOException("Missing firmware backup file " + name);
        InputStream in = resolver.openInputStream(uri);
        if (in == null) throw new IOException("Cannot open " + name);
        return in;
    }
}
