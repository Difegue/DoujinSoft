package com.difegue.doujinsoft.utils;

import com.xperia64.diyedit.FileByteOperations;
import com.xperia64.diyedit.editors.GameEdit;
import com.xperia64.diyedit.editors.MangaEdit;
import com.xperia64.diyedit.editors.RecordEdit;
import com.xperia64.diyedit.metadata.Metadata;

import java.io.File;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Deals with .mio files and their positioning in the database.
 */
public class MioStorage {

    public static String computeMioHash(byte[] data) {

        try {
            MessageDigest messageDigest = MessageDigest.getInstance("MD5");
            messageDigest.update(data);
            byte[] digest = messageDigest.digest();

            return convertByteToHex(digest);
        } catch (NoSuchAlgorithmException e) {
            return "";
        }

    }

    /**
     * Hash of a mio ignoring the header fields that differ between copies of the
     * same
     * mio (16-bit checksum at 0x10, a 16-bit field at 0xAC that varies between
     * identical copies, then serial/ID, creator ID, timestamp, lock flag, cartridge
     * ID: 0xCF-0xFF).
     */
    public static String computeContentHash(byte[] data) {
        byte[] copy = data.clone();
        java.util.Arrays.fill(copy, 0x10, 0x12, (byte) 0);
        java.util.Arrays.fill(copy, 0xAC, 0xAE, (byte) 0);
        java.util.Arrays.fill(copy, 0xCF, 0x100, (byte) 0);
        return computeMioHash(copy);
    }

    private static String convertByteToHex(byte[] byteData) {

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < byteData.length; i++) {
            sb.append(Integer.toString((byteData[i] & 0xff) + 0x100, 16).substring(1));
        }

        return sb.toString();
    }

    public static void ScanForNewMioFiles(String dataDir, Logger logger) throws SQLException {
        File[] files = new File(dataDir + "/mio/").listFiles();

        for (File f : files) {
            if (!f.isDirectory()) {
                try (Connection connection = DriverManager
                        .getConnection("jdbc:sqlite:" + dataDir + "/mioDatabase.sqlite")) {
                    byte[] mioData = FileByteOperations.read(f.getAbsolutePath());
                    Metadata metadata = new Metadata(mioData);
                    String hash = MioStorage.computeMioHash(mioData);
                    String ID = MioUtils.computeMioID(metadata);
                    String creatorId = metadata.getCreatorId();
                    String cartridgeId = metadata.getCartridgeId();
                    int type = mioData.length;
                    String contentHash = computeContentHash(mioData);
                    PreparedStatement insertQuery = parseMioBase(metadata, hash, ID, creatorId, connection, type,
                            contentHash);

                    // The file is game, manga or record, depending on its size.
                    if (mioData.length == MioUtils.Types.GAME) {
                        GameEdit game = new GameEdit(mioData);

                        // Game-specific: add the preview picture and isNsfw flag.
                        // CreatorID is added here as it was put in later - ditto for Manga/Records.
                        insertQuery.setString(9, MioUtils.mapColorByte(game.getCartColor()));
                        insertQuery.setString(10, MioUtils.mapColorByte(game.getLogoColor()));
                        insertQuery.setInt(11, game.getLogo());
                        insertQuery.setString(12, MioUtils.getBase64GamePreview(mioData));
                        insertQuery.setString(13, creatorId);
                        insertQuery.setBoolean(14, false);
                        insertQuery.setString(15, cartridgeId);
                        insertQuery.setString(16, contentHash);

                        logger.log(Level.INFO, "Game;" + hash + ";" + ID + ";" + game.getName() + "\n");
                    }

                    if (mioData.length == MioUtils.Types.MANGA) {
                        MangaEdit manga = new MangaEdit(mioData);

                        // Manga-specific: add the panels
                        insertQuery.setString(9, MioUtils.mapColorByte(manga.getMangaColor()));
                        insertQuery.setString(10, MioUtils.mapColorByte(manga.getLogoColor()));
                        insertQuery.setInt(11, manga.getLogo());
                        insertQuery.setString(12, MioUtils.getBase64Manga(mioData, 0));
                        insertQuery.setString(13, MioUtils.getBase64Manga(mioData, 1));
                        insertQuery.setString(14, MioUtils.getBase64Manga(mioData, 2));
                        insertQuery.setString(15, MioUtils.getBase64Manga(mioData, 3));
                        insertQuery.setString(16, creatorId);
                        insertQuery.setString(17, cartridgeId);
                        insertQuery.setString(18, contentHash);

                        logger.log(Level.INFO, "Manga;" + hash + ";" + ID + ";" + manga.getName() + "\n");
                    }

                    if (mioData.length == MioUtils.Types.RECORD) {
                        RecordEdit record = new RecordEdit(mioData);

                        insertQuery.setString(9, MioUtils.mapColorByte(record.getRecordColor()));
                        insertQuery.setString(10, MioUtils.mapColorByte(record.getLogoColor()));
                        insertQuery.setInt(11, record.getLogo());
                        insertQuery.setString(12, creatorId);
                        insertQuery.setString(13, cartridgeId);
                        insertQuery.setString(14, contentHash);

                        logger.log(Level.INFO, "Record;" + hash + ";" + ID + ";" + record.getName() + "\n");
                    }

                    logger.log(Level.INFO, "Inserting into DB");

                    insertQuery.executeUpdate();
                    insertQuery.close();
                    consumeMio(f, hash, type);
                } catch (SQLException e) {
                    logger.log(Level.SEVERE,
                            "Couldn't insert this mio in the database - Likely a duplicate file, moving on.");
                    new File(dataDir + "/duplicates").mkdirs();
                    File target = new File(dataDir + "/duplicates/" + f.getName());
                    if (target.exists())
                        target.delete();
                    f.renameTo(target);
                    logger.log(Level.SEVERE, e.getMessage());
                }
            }
        }
    }

    /*
     * Standard parsing for every .mio file - Returns the first values of the final
     * SQL Statement.
     */
    private static PreparedStatement parseMioBase(Metadata mio, String hash, String ID, String creatorID, Connection co,
            int type, String contentHash)
            throws SQLException {

        PreparedStatement ret = null;
        String query = "";
        String table = "";

        switch (type) {
            case MioUtils.Types.GAME:
                table = "Games";
                query = "INSERT INTO Games VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
                break;
            case MioUtils.Types.MANGA:
                table = "Manga";
                query = "INSERT INTO Manga VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
                break;
            case MioUtils.Types.RECORD:
                table = "Records";
                query = "INSERT INTO Records VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
                break;
        }

        // Caught by the caller like a primary key clash: the file goes to /duplicates.
        try (PreparedStatement check = co.prepareStatement("SELECT 1 FROM " + table + " WHERE contentHash = ?")) {
            check.setString(1, contentHash);
            if (check.executeQuery().next())
                throw new SQLException("Same content as an existing mio, only the header differs.");
        }

        ret = co.prepareStatement(query);

        String normalizedName = mio.getName().replaceAll("\\p{Punct}", "z");

        ret.setString(1, hash);
        ret.setString(2, ID);
        ret.setString(3, mio.getName());
        ret.setString(4, normalizedName);
        ret.setString(5, mio.getCreator());
        ret.setString(6, mio.getBrand());
        ret.setString(7, mio.getDescription());

        int timestamp = mio.getTimestamp();
        // If the timestamp is larger than today's date, set it to today's date
        if (MioUtils.DIY_TIMESTAMP_ORIGIN.plusDays(timestamp).toLocalDate().isAfter(LocalDate.now()))
            timestamp = (int) MioUtils.DIY_TIMESTAMP_ORIGIN.until(ZonedDateTime.now(), ChronoUnit.DAYS);

        ret.setInt(8, timestamp);

        return ret;
    }

    /*
     * Compress file, move to directory and delete initial file.
     */
    private static boolean consumeMio(File f, String hash, int type) {
        Logger SQLog = Logger.getLogger("SQLite");
        String baseDir = "";

        switch (type) {
            case (MioUtils.Types.GAME):
                baseDir = f.getParent() + "/game/";
                break;
            case (MioUtils.Types.MANGA):
                baseDir = f.getParent() + "/manga/";
                break;
            case (MioUtils.Types.RECORD):
                baseDir = f.getParent() + "/record/";
                break;
        }

        // Create directories if they don't exist
        if (!new File(baseDir).exists())
            new File(baseDir).mkdirs();

        SQLog.log(Level.INFO, "Moving file to " + baseDir + hash + ".miozip");
        File f2 = new File(baseDir + hash + ".miozip");

        try {

            if (f2.exists())
                throw new Exception("Destination miozip already exists! How could this happen?");

            MioCompress.compressMio(f, f2, f.getName());
            // Only delete the initial .mio if the zipped variant has been properly
            // processed
            if (f2.exists())
                f.delete();

            return true;
        } catch (Exception e) {
            e.printStackTrace();
            return false;
        }
    }

    /**
     * Fill content hashes for database rows created before contentHash was added.
     * Existing hashes are left untouched and duplicate entries are only reported.
     */
    public static String BackfillContentHashes(Connection connection, String dataDir, Logger logger, int type)
            throws SQLException {

        StringBuilder output = new StringBuilder();

        String table = "";
        String subdirectory = "";

        switch (type) {
            case MioUtils.Types.GAME:
                table = "Games";
                subdirectory = "game";
                break;
            case MioUtils.Types.MANGA:
                table = "Manga";
                subdirectory = "manga";
                break;
            case MioUtils.Types.RECORD:
                table = "Records";
                subdirectory = "record";
                break;
        }

        int updated = 0;
        int unreadable = 0;
        File uncompressedFile = null;
        logger.log(Level.INFO, "Scanning and generating contenthash for files in " + subdirectory);

        File[] gameFiles = new File(dataDir + "/mio/" + subdirectory).listFiles();
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE " + table + " SET contentHash = ? WHERE hash = ? AND contentHash IS NULL")) {

            for (File f : gameFiles) {
                if (!f.isDirectory()) {
                    try {
                        // Assumes standard FS structure of every mio being named its DB hash
                        String hash = f.getName().replace(".miozip", "");
                        uncompressedFile = MioCompress.uncompressMio(f);
                        byte[] mioData = FileByteOperations.read(uncompressedFile.getAbsolutePath());
                        String contentHash = computeContentHash(mioData);

                        update.setString(1, contentHash);
                        update.setString(2, hash);
                        updated += update.executeUpdate();
                    } catch (Exception e) {
                        unreadable++;
                        output.append("Unreadable: ").append(f.getName()).append("\n");
                        logger.log(Level.WARNING, table + ": cannot backfill content hash for " + f.getName(), e);
                        continue;
                    } finally {
                        if (uncompressedFile != null && uncompressedFile.exists()) {
                            uncompressedFile.delete();
                        }
                    }
                }
            }
        }

        output.append(
                "\n\n\nTable " + table + " -- " + "Updated " + updated + " files -- " + unreadable
                        + " files were unreadable\n");

        // Check for duplicate content hashes in the table
        try (PreparedStatement duplicates = connection.prepareStatement(
                "SELECT contentHash, group_concat(hash || ' ' || name, '\n    ') AS members "
                        + "FROM " + table + " WHERE contentHash IS NOT NULL "
                        + "GROUP BY contentHash HAVING count(*) > 1")) {
            try (ResultSet rows = duplicates.executeQuery()) {
                while (rows.next()) {
                    output.append("  duplicates of hash ")
                            .append(rows.getString("contentHash"))
                            .append(": \n    ")
                            .append(rows.getString("members"))
                            .append("\n");
                }
            }
        }

        return output.toString();
    }

    /*
     * Test method to update files in /mio directory with creatorIDs.
     * This is split into subdirectories (games, manga, and records) due to the size
     * of the return string.
     */
    public static void UpdateMetadata(Connection connection, String dataDir, Logger logger, String subdirectory)
            throws SQLException {
        File[] gameFiles = new File(dataDir + "/mio/" + subdirectory).listFiles();

        PreparedStatement query = null;
        File uncompressedFile = null;
        logger.log(Level.INFO, "Mio metadata update: Looping Files - " + subdirectory);

        for (File f : gameFiles) {
            if (!f.isDirectory()) {
                try {
                    uncompressedFile = MioCompress.uncompressMio(f);
                    byte[] mioData = FileByteOperations.read(uncompressedFile.getAbsolutePath());

                    Metadata metadata = new Metadata(mioData);
                    String hash = MioStorage.computeMioHash(mioData);
                    String name = metadata.getName();
                    String desc = metadata.getDescription();
                    String brand = metadata.getBrand();
                    String creator = metadata.getCreator();
                    String creatorId = metadata.getCreatorId();
                    String cartridgeId = metadata.getCartridgeId();

                    int type = mioData.length;

                    // Log and execute query
                    query = UpdateMetadataQuery(connection, type, hash, name, desc, brand, creator, creatorId,
                            cartridgeId);
                    logger.log(Level.INFO, query.toString());
                    query.executeUpdate();
                    uncompressedFile.delete();
                } catch (Exception e) {
                    logger.log(Level.SEVERE, e.getMessage());
                    continue;
                } finally {
                    if (uncompressedFile != null && uncompressedFile.exists()) {
                        uncompressedFile.delete();
                    }
                }
            }
        }
    }

    /*
     * Test method to get SQL statement to update creator ID
     */
    private static PreparedStatement UpdateMetadataQuery(Connection co, int type, String hash, String name, String desc,
            String brand, String creator, String creatorId, String cartridgeId) throws Exception {
        PreparedStatement ret = null;
        String update = "";

        switch (type) {
            case MioUtils.Types.GAME:
                update = "UPDATE Games SET name = ?, description = ?, brand = ?, creator = ?, creatorID = ?, cartridgeID = ? WHERE hash == ?; ";
                break;
            case MioUtils.Types.MANGA:
                update = "UPDATE Manga SET name = ?, description = ?, brand = ?, creator = ?, creatorID = ?, cartridgeID = ? WHERE hash == ?;";
                break;
            case MioUtils.Types.RECORD:
                update = "UPDATE Records SET name = ?, description = ?, brand = ?, creator = ?, creatorID = ?, cartridgeID = ? WHERE hash == ?;";
                break;
            default:
                throw new Exception("Invalid file size");
        }

        ret = co.prepareStatement(update);

        ret.setString(1, name);
        ret.setString(2, desc);
        ret.setString(3, brand);
        ret.setString(4, creator);
        ret.setString(5, creatorId);
        ret.setString(6, cartridgeId);
        ret.setString(7, hash);

        return ret;
    }

}
