package io.github.lunasaw.voglander.service.export;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import io.github.lunasaw.voglander.common.exception.ServiceException;
import io.github.lunasaw.voglander.common.exception.ServiceExceptionEnum;
import io.github.lunasaw.voglander.manager.domaon.dto.DeviceExportRowDTO;

/** Bounded RFC 4180 records. Null is empty, literal text is always quoted. */
final class DeviceCsv {
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final int maxRows;
    private final int maxBytes;
    private int count;

    DeviceCsv(DeviceExportProperties limits) {
        maxRows = limits.getMaxRows();
        maxBytes = limits.getMaxBytes();
        write("deviceId,name,type,status\r\n");
    }

    void append(DeviceExportRowDTO row) {
        if (count >= maxRows) throw limit();
        write(text(row.getDeviceId()) + "," + text(row.getName()) + "," + number(row.getType()) + ","
            + number(row.getStatus()) + "\r\n");
        count++;
    }

    int rows() {
        return count;
    }

    byte[] bytes() {
        return output.toByteArray();
    }

    private void write(String record) {
        byte[] encoded = record.getBytes(StandardCharsets.UTF_8);
        if (encoded.length > maxBytes - output.size()) throw limit();
        output.writeBytes(encoded);
    }

    private static String number(Integer value) {
        return value == null ? "" : value.toString();
    }

    private static String text(String value) {
        if (value == null) return "";
        // Reject embedded C0 controls other than those we can safely preserve in a quoted field.
        if (value.chars().anyMatch(c -> Character.isISOControl(c) && c != '\r' && c != '\n' && c != '\t')) {
            throw new ServiceException(ServiceExceptionEnum.TASK_PAYLOAD_INVALID);
        }
        int first = 0;
        while (first < value.length()) {
            char c = value.charAt(first);
            if (!Character.isWhitespace(c) && !Character.isSpaceChar(c) && Character.getType(c) != Character.FORMAT) break;
            first++;
        }
        boolean escape = (!value.isEmpty() && "\t\r\n".indexOf(value.charAt(0)) >= 0)
            || (first < value.length() && "=+-@".indexOf(value.charAt(first)) >= 0);
        return "\"" + (escape ? "'" : "") + value.replace("\"", "\"\"") + "\"";
    }

    private static ServiceException limit() {
        return new ServiceException(ServiceExceptionEnum.TASK_LIMIT_EXCEEDED);
    }
}
