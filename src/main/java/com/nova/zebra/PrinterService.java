package com.nova.zebra;

import com.zebra.sdk.comm.TcpConnection;
import com.zebra.sdk.printer.PrinterLanguage;
import com.zebra.sdk.printer.ZebraPrinterFactory;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.locks.ReentrantLock;

final class PrinterService {
    private final Settings settings;
    private final Map<String, ReentrantLock> locks = new HashMap<>();

    PrinterService(Settings settings) {
        this.settings = settings;
        settings.printers().forEach((id, printer) -> locks.putIfAbsent(key(printer), new ReentrantLock()));
    }

    ReentrantLock lock(String id) {
        return locks.get(key(settings.printers().get(id)));
    }

    private String key(Settings.Printer printer) {
        return printer.host() + ":" + printer.port();
    }

    Object execute(String id, String zpl) throws Exception {
        var printer = settings.printers().get(id);
        var connection = new TcpConnection(printer.host(), printer.port(), settings.timeout(), 200);
        try {
            connection.open();
            if (zpl != null) {
                connection.write(zpl.getBytes(StandardCharsets.UTF_8));
                return Map.of("printerId", id, "state", "sent", "completionConfirmed", false);
            }
            var status = ZebraPrinterFactory.getInstance(PrinterLanguage.ZPL, connection).getCurrentStatus();
            return Map.of(
                    "printerId", id,
                    "ready", status.isReadyToPrint,
                    "paused", status.isPaused,
                    "headOpen", status.isHeadOpen,
                    "paperOut", status.isPaperOut,
                    "ribbonOut", status.isRibbonOut,
                    "headTooHot", status.isHeadTooHot,
                    "receiveBufferFull", status.isReceiveBufferFull,
                    "labelsRemainingInBatch", status.labelsRemainingInBatch);
        } finally {
            try {
                connection.close();
            } catch (Exception ignored) {
                // A close failure must not replace the send result or trigger a duplicate print.
            }
        }
    }
}
