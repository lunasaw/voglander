package io.github.lunasaw.voglander.intergration.wrapper.gb28181.server.command;

import java.util.function.Consumer;
import javax.sip.DialogTerminatedEvent;
import javax.sip.IOExceptionEvent;
import javax.sip.RequestEvent;
import javax.sip.ResponseEvent;
import javax.sip.SipListener;
import javax.sip.TimeoutEvent;
import javax.sip.TransactionTerminatedEvent;

/** Only our explicitly owned INFO transactions bypass the SDK's generic non-2xx INVITE cleanup. */
public final class ArchiveInfoListenerConfiguration {
    private ArchiveInfoListenerConfiguration() {}

    public static SipListener wrap(SipListener original, ArchiveInfoTransport transport) {
        return wrap(original,transport,e->{});
    }

    public static SipListener wrap(SipListener original, ArchiveInfoTransport transport, Consumer<ResponseEvent> observer) {
        return new SipListener() {
            @Override public void processRequest(RequestEvent e) { original.processRequest(e); }
            @Override public void processResponse(ResponseEvent e) {
                if (!transport.handle(e)) {
                    observer.accept(e);
                    original.processResponse(e);
                }
            }
            @Override public void processTimeout(TimeoutEvent e) {
                if (!transport.handle(e)) original.processTimeout(e);
            }
            @Override public void processIOException(IOExceptionEvent e) { original.processIOException(e); }
            @Override public void processTransactionTerminated(TransactionTerminatedEvent e) { original.processTransactionTerminated(e); }
            @Override public void processDialogTerminated(DialogTerminatedEvent e) { original.processDialogTerminated(e); }
        };
    }
}
