package com.termux.api.apis;

import android.annotation.SuppressLint;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.Telephony.BaseMmsColumns;
import android.provider.Telephony.Mms;
import android.util.JsonWriter;

import androidx.annotation.Nullable;

import com.termux.api.TermuxApiReceiver;
import com.termux.api.util.ResultReturner;
import com.termux.api.util.ResultReturner.ResultJsonWriter;
import com.termux.shared.logger.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;

/**
 * List MMS messages, including their text and the content types of their attachments.
 *
 * MMS messages are stored in a different table than SMS messages, and their addresses and parts
 * (text, images, etc) are stored in separate tables as well, so they cannot be listed with
 * {@link SmsInboxAPI}.
 *
 * **See Also:**
 * - https://developer.android.com/reference/android/provider/Telephony.Mms
 * - https://developer.android.com/reference/android/provider/Telephony.BaseMmsColumns
 * - https://developer.android.com/reference/android/provider/Telephony.Mms.Addr
 * - https://developer.android.com/reference/android/provider/Telephony.Mms.Part
 */
public class MmsInboxAPI {

    /** The `type` values of `content://mms/<id>/addr` rows, as per the MMS encapsulation spec. */
    private static final int ADDR_TYPE_FROM = 0x89; // 137
    private static final int ADDR_TYPE_TO = 0x97; // 151

    /** The address stored for the device itself in `content://mms/<id>/addr` rows. */
    private static final String ADDR_INSERT_ADDRESS_TOKEN = "insert-address-token";

    private static final String CONTENT_TYPE_TEXT_PLAIN = "text/plain";
    private static final String CONTENT_TYPE_SMIL = "application/smil";

    private static final String LOG_TAG = "MmsInboxAPI";

    public static void onReceive(TermuxApiReceiver apiReceiver, final Context context, Intent intent) {
        Logger.logDebug(LOG_TAG, "onReceive");

        // Write the content of a single part, like an image listed in `attachments`, instead of
        // listing messages.
        final long partID = intent.getLongExtra("part-id", -1);
        if (partID >= 0) {
            writePartContent(apiReceiver, context, intent, partID);
            return;
        }

        String value;

        final int messageOffset = intent.getIntExtra("offset", 0);
        final int messageLimit = intent.getIntExtra("limit", 10);
        final int messageBox = intent.getIntExtra("type", Mms.MESSAGE_BOX_INBOX);
        final String messageSelection = intent.getStringExtra("message-selection");

        /*
           NOTE: Like `SmsInboxAPI`, the default sort order is 'date DESC' and the order is
           reversed by default so that the latest messages are printed at the end. If the order
           should not be reversed, then pass the `message-return-no-order-reverse` extra.
         */
        value = intent.getStringExtra("message-sort-order");
        if (value == null || value.isEmpty()) {
            value = "date DESC";
        }
        final String messageSortOrder = value;

        final boolean messageReturnNoOrderReverse = intent.getBooleanExtra("message-return-no-order-reverse", false);

        final Uri contentURI = messageBoxToContentURI(messageBox);

        ResultReturner.returnData(apiReceiver, intent, new ResultJsonWriter() {
            @Override
            public void writeJson(JsonWriter out) throws Exception {
                getAllMms(context, out, contentURI,
                        messageOffset, messageLimit,
                        messageSelection, messageSortOrder,
                        messageReturnNoOrderReverse);
            }
        });
    }

    private static void writePartContent(TermuxApiReceiver apiReceiver, final Context context, Intent intent, final long partID) {
        ResultReturner.returnData(apiReceiver, intent, new ResultReturner.BinaryOutput() {
            @Override
            public void writeResult(OutputStream out) throws Exception {
                Uri partURI = Uri.parse("content://mms/part/" + partID);
                try (InputStream in = context.getContentResolver().openInputStream(partURI)) {
                    if (in == null) {
                        throw new IOException("Failed to open MMS part " + partID);
                    }
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) != -1) {
                        out.write(buffer, 0, read);
                    }
                }
            }
        });
    }

    public static void getAllMms(Context context, JsonWriter out,
                                 Uri contentURI,
                                 int messageOffset, int messageLimit,
                                 String messageSelection,
                                 String messageSortOrder,
                                 boolean messageReturnNoOrderReverse) throws IOException {
        ContentResolver cr = context.getContentResolver();

        messageSortOrder = SmsInboxAPI.getSortOrder(messageSortOrder, messageOffset, messageLimit);

        try (Cursor messageCursor = cr.query(contentURI, null,
                messageSelection, null,
                messageSortOrder)) {
            out.beginArray();
            if (messageCursor == null) {
                out.endArray();
                return;
            }

            int messageCount = messageCursor.getCount();
            if (messageReturnNoOrderReverse) {
                messageCursor.moveToFirst();
            } else {
                messageCursor.moveToLast();
            }

            Map<String, String> nameCache = new HashMap<>();

            for (int i = 0; i < messageCount; i++) {
                writeElement(messageCursor, out, nameCache, context);

                if (messageReturnNoOrderReverse) {
                    messageCursor.moveToNext();
                } else {
                    messageCursor.moveToPrevious();
                }
            }
            out.endArray();
        }
    }

    @SuppressLint("SimpleDateFormat")
    private static void writeElement(Cursor c, JsonWriter out, Map<String, String> nameCache, Context context) throws IOException {
        SimpleDateFormat dateFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
        ContentResolver cr = context.getContentResolver();

        int index;
        long mmsID = c.getLong(c.getColumnIndexOrThrow(Mms._ID));
        int threadID = c.getInt(c.getColumnIndexOrThrow(BaseMmsColumns.THREAD_ID));
        int messageBox = c.getInt(c.getColumnIndexOrThrow(BaseMmsColumns.MESSAGE_BOX));
        // MMS dates are stored in seconds, unlike SMS dates which are stored in milliseconds.
        long mmsDate = c.getLong(c.getColumnIndexOrThrow(BaseMmsColumns.DATE)) * 1000L;

        String messageType = getMessageType(messageBox);
        // For received messages the address of interest is the sender, and for other messages it
        // is the recipient.
        String mmsAddress = getAddress(cr, mmsID,
                messageBox == Mms.MESSAGE_BOX_INBOX ? ADDR_TYPE_FROM : ADDR_TYPE_TO);
        String mmsSenderName = mmsAddress == null ? null : SmsInboxAPI.getContactNameFromNumber(nameCache, context, mmsAddress);

        out.beginObject();
        out.name("threadid").value(threadID);
        out.name("type").value(messageType);

        index = c.getColumnIndex(BaseMmsColumns.READ);
        if (index >= 0) {
            out.name("read").value(c.getInt(index) != 0);
        }

        // The PDU type, like `128` for a sent message, `130` for a notification of a message that
        // has not been downloaded yet and `132` for a downloaded message.
        index = c.getColumnIndex(BaseMmsColumns.MESSAGE_TYPE);
        if (index >= 0) {
            out.name("m_type").value(c.getInt(index));
        }

        if (mmsSenderName != null) {
            if (messageType.equals("inbox")) {
                out.name("sender").value(mmsSenderName);
            } else {
                out.name("sender").value("You");
            }
        }

        out.name("address").value(mmsAddress);
        out.name("received").value(dateFormat.format(new Date(mmsDate)));

        index = c.getColumnIndex(BaseMmsColumns.SUBJECT);
        if (index >= 0 && !c.isNull(index)) {
            int charsetIndex = c.getColumnIndex(BaseMmsColumns.SUBJECT_CHARSET);
            int charset = charsetIndex >= 0 && !c.isNull(charsetIndex) ? c.getInt(charsetIndex) : 0;
            out.name("subject").value(decodeSubject(c.getString(index), charset));
        }

        writeParts(cr, mmsID, out);

        out.name("_id").value(mmsID);

        // The subscription (SIM) the message belongs to. It is less than `0` if the subscription
        // could not be determined.
        index = c.getColumnIndex(BaseMmsColumns.SUBSCRIPTION_ID);
        if (index >= 0) {
            out.name("sub_id").value(c.getInt(index));
        }

        out.endObject();
    }

    /**
     * Write the `body` as the concatenation of all `text/plain` parts, and the `attachments`
     * array for all other parts except the SMIL layout part.
     */
    private static void writeParts(ContentResolver cr, long mmsID, JsonWriter out) throws IOException {
        StringBuilder body = new StringBuilder();
        boolean hasBody = false;

        Uri partURI = Uri.parse("content://mms/" + mmsID + "/part");
        try (Cursor partCursor = cr.query(partURI, null, null, null, Mms.Part.SEQ + " ASC")) {
            if (partCursor != null) {
                int idIndex = partCursor.getColumnIndexOrThrow(Mms.Part._ID);
                int contentTypeIndex = partCursor.getColumnIndexOrThrow(Mms.Part.CONTENT_TYPE);
                int textIndex = partCursor.getColumnIndex(Mms.Part.TEXT);
                int dataIndex = partCursor.getColumnIndex(Mms.Part._DATA);
                int charsetIndex = partCursor.getColumnIndex(Mms.Part.CHARSET);
                int nameIndex = partCursor.getColumnIndex(Mms.Part.NAME);
                int fileNameIndex = partCursor.getColumnIndex(Mms.Part.FILENAME);
                int contentLocationIndex = partCursor.getColumnIndex(Mms.Part.CONTENT_LOCATION);

                boolean attachmentsStarted = false;
                while (partCursor.moveToNext()) {
                    long partID = partCursor.getLong(idIndex);
                    String contentType = partCursor.getString(contentTypeIndex);

                    if (CONTENT_TYPE_SMIL.equalsIgnoreCase(contentType)) {
                        continue;
                    }

                    if (CONTENT_TYPE_TEXT_PLAIN.equalsIgnoreCase(contentType)) {
                        String text = null;
                        if (textIndex >= 0 && !partCursor.isNull(textIndex)) {
                            text = partCursor.getString(textIndex);
                        } else if (dataIndex >= 0 && !partCursor.isNull(dataIndex)) {
                            // Long text may be stored in a file instead of the `text` column.
                            int charset = charsetIndex >= 0 && !partCursor.isNull(charsetIndex) ? partCursor.getInt(charsetIndex) : 0;
                            text = readPartText(cr, partID, charset);
                        }

                        if (text != null) {
                            if (hasBody) {
                                body.append("\n");
                            }
                            body.append(text);
                            hasBody = true;
                        }
                        continue;
                    }

                    if (!attachmentsStarted) {
                        out.name("attachments").beginArray();
                        attachmentsStarted = true;
                    }
                    out.beginObject();
                    out.name("part_id").value(partID);
                    out.name("content_type").value(contentType);
                    String name = getFirstNonEmptyString(partCursor, fileNameIndex, nameIndex, contentLocationIndex);
                    if (name != null) {
                        out.name("name").value(name);
                    }
                    out.endObject();
                }

                if (attachmentsStarted) {
                    out.endArray();
                }
            }
        }

        out.name("body").value(hasBody ? body.toString() : null);
    }

    /**
     * The MMS provider stores the subject bytes as an `ISO-8859-1` string and their charset as an
     * IANA MIBenum value in the `sub_cs` column, so decode the bytes with that charset.
     */
    private static String decodeSubject(String subject, int mibEnum) {
        Charset charset = getCharset(mibEnum);
        if (charset == null) {
            return subject;
        }
        // Not stored as `ISO-8859-1` bytes, like if inserted by an app as a normal string.
        for (int i = 0; i < subject.length(); i++) {
            if (subject.charAt(i) > 0xFF) {
                return subject;
            }
        }
        return new String(subject.getBytes(StandardCharsets.ISO_8859_1), charset);
    }

    /** Get the charset for an IANA MIBenum value, as used in MMS PDUs. */
    @Nullable
    private static Charset getCharset(int mibEnum) {
        String charsetName = getCharsetName(mibEnum);
        if (charsetName == null || !Charset.isSupported(charsetName)) {
            return null;
        }
        return Charset.forName(charsetName);
    }

    @Nullable
    private static String getCharsetName(int mibEnum) {
        switch (mibEnum) {
            case 3: return "US-ASCII";
            case 4: return "ISO-8859-1";
            case 17: return "Shift_JIS";
            case 38: return "EUC-KR";
            case 106: return "UTF-8";
            case 1013: return "UTF-16BE";
            case 1014: return "UTF-16LE";
            case 1015: return "UTF-16";
            case 2025: return "GB2312";
            case 2026: return "Big5";
            default: return null;
        }
    }

    @Nullable
    private static String readPartText(ContentResolver cr, long partID, int mibEnum) {
        Uri partURI = Uri.parse("content://mms/part/" + partID);
        try (InputStream in = cr.openInputStream(partURI)) {
            if (in == null) {
                return null;
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int read;
            while ((read = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, read);
            }
            Charset charset = getCharset(mibEnum);
            return new String(buffer.toByteArray(), charset != null ? charset : StandardCharsets.UTF_8);
        } catch (IOException e) {
            Logger.logStackTraceWithMessage(LOG_TAG, "Failed to read text of MMS part " + partID, e);
            return null;
        }
    }

    @Nullable
    private static String getAddress(ContentResolver cr, long mmsID, int addressType) {
        Uri addrURI = Uri.parse("content://mms/" + mmsID + "/addr");
        try (Cursor addrCursor = cr.query(addrURI, new String[]{Mms.Addr.ADDRESS},
                Mms.Addr.TYPE + " = ?", new String[]{String.valueOf(addressType)}, null)) {
            if (addrCursor == null) {
                return null;
            }

            StringBuilder addresses = new StringBuilder();
            while (addrCursor.moveToNext()) {
                String address = addrCursor.getString(0);
                if (address == null || address.isEmpty() || ADDR_INSERT_ADDRESS_TOKEN.equals(address)) {
                    continue;
                }
                if (addresses.length() > 0) {
                    addresses.append(",");
                }
                addresses.append(address);
            }
            return addresses.length() > 0 ? addresses.toString() : null;
        }
    }

    @Nullable
    private static String getFirstNonEmptyString(Cursor c, int... indexes) {
        for (int index : indexes) {
            if (index >= 0 && !c.isNull(index)) {
                String value = c.getString(index);
                if (value != null && !value.isEmpty()) {
                    return value;
                }
            }
        }
        return null;
    }

    private static String getMessageType(int messageBox) {
        switch (messageBox) {
            case Mms.MESSAGE_BOX_INBOX:
                return "inbox";
            case Mms.MESSAGE_BOX_SENT:
                return "sent";
            case Mms.MESSAGE_BOX_DRAFTS:
                return "draft";
            case Mms.MESSAGE_BOX_OUTBOX:
                return "outbox";
            default:
                return "";
        }
    }

    private static Uri messageBoxToContentURI(int messageBox) {
        switch (messageBox) {
            case Mms.MESSAGE_BOX_INBOX:
                return Mms.Inbox.CONTENT_URI;
            case Mms.MESSAGE_BOX_SENT:
                return Mms.Sent.CONTENT_URI;
            case Mms.MESSAGE_BOX_DRAFTS:
                return Mms.Draft.CONTENT_URI;
            case Mms.MESSAGE_BOX_OUTBOX:
                return Mms.Outbox.CONTENT_URI;
            case Mms.MESSAGE_BOX_ALL:
            default:
                return Mms.CONTENT_URI;
        }
    }

}
