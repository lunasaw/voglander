package io.github.lunasaw.voglander.web.api.vision.plugin.intake;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Sends one already-quarantined ZIP to an operator-owned local broker; never starts a process or accepts a client URI. */
@Service
@ConditionalOnProperty(prefix="voglander.vision-plugins",name={"enabled","intake.enabled","intake.transport-enabled"},havingValue="true")
public class VisionPluginValidatorTransport {
    private static final int MAX_FRAME=16*1024;
    private static final String PROTOCOL="voglander.vision.intake.transport.v1";
    private final VisionPluginIntake intake;
    private final ObjectMapper codec;
    private final Path socket;
    private final String site;
    private final Duration timeout;
    private final Semaphore inFlight=new Semaphore(1);

    @Autowired
    public VisionPluginValidatorTransport(VisionPluginIntake intake,ObjectMapper codec,
        @Value("${voglander.vision-plugins.intake.validator-socket:}") String socket,
        @Value("${voglander.vision-plugins.site-key:single-site}") String site) {
        this(intake,codec,socket.isEmpty()?null:Path.of(socket),site,Duration.ofSeconds(12));
    }

    VisionPluginValidatorTransport(VisionPluginIntake intake,ObjectMapper codec,Path socket,String site,Duration timeout) {
        this.intake=intake;
        this.codec=codec.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.socket=socket;
        this.site=site;
        this.timeout=timeout;
    }

    private record Request(String protocol,String site,String ticket,String zipSha256,long compressedBytes) {}
    private record Reply(VisionPluginIntake.ValidationReceipt receipt,String signature,String errorCode) {}

    public VisionPluginIntake.Ticket validate(String ticketId) {
        var ticket=intake.read(ticketId);
        if ("ACCEPTED".equals(ticket.state())) return ticket;
        if (!"QUARANTINED".equals(ticket.state())) throw new ResponseStatusException(HttpStatus.CONFLICT,"制品尚未完成隔离落盘");
        if (!inFlight.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,"可信验证通道正在处理其他票据");
        try {
            verifySocket();
            long deadline=System.nanoTime()+timeout.toNanos();
            try (var stream=intake.open(ticket.ticket(),ticket.zipSha256());
                 var channel=SocketChannel.open(StandardProtocolFamily.UNIX);
                 var ready=Selector.open()) {
                channel.configureBlocking(false);
                var key=channel.register(ready,0);
                if(!channel.connect(UnixDomainSocketAddress.of(socket))) {
                    while(!channel.finishConnect()) await(ready,key,SelectionKey.OP_CONNECT,deadline);
                }
                byte[] metadata=codec.writeValueAsBytes(new Request(PROTOCOL,site,ticket.ticket(),ticket.zipSha256(),ticket.compressedBytes()));
                write(channel,ready,key,ByteBuffer.allocate(4).putInt(metadata.length).flip(),deadline);
                write(channel,ready,key,ByteBuffer.wrap(metadata),deadline);
                byte[] chunk=new byte[64*1024];
                long remaining=ticket.compressedBytes();
                while(remaining>0) {
                    int size=stream.read(chunk,0,(int)Math.min(chunk.length,remaining));
                    if(size<=0) throw unavailable();
                    write(channel,ready,key,ByteBuffer.wrap(chunk,0,size),deadline);
                    remaining-=size;
                }
                if(stream.read()!=-1) throw unavailable();
                channel.shutdownOutput();
                var length=ByteBuffer.allocate(4);
                read(channel,ready,key,length,deadline);
                int count=length.flip().getInt();
                if(count<1 || count>MAX_FRAME) throw unavailable();
                var frame=ByteBuffer.allocate(count);
                read(channel,ready,key,frame,deadline);
                var reply=codec.readValue(frame.array(),Reply.class);
                if(reply.errorCode()!=null) {
                    if(reply.receipt()!=null || reply.signature()!=null) throw unavailable();
                    throw brokerFailure(reply.errorCode());
                }
                var proof=reply.receipt();
                if(proof==null || !ticket.ticket().equals(proof.ticket()) || !ticket.zipSha256().equals(proof.zipSha256())
                    || reply.signature()==null || reply.signature().length()>100) throw unavailable();
                byte[] signed=Base64.getDecoder().decode(reply.signature());
                return intake.accept(proof,signed);
            }
        } catch(IOException | IllegalArgumentException | UnsupportedOperationException failure) {
            throw unavailable();
        } finally {
            inFlight.release();
        }
    }

    private void verifySocket() throws IOException {
        if(socket==null || !socket.isAbsolute() || !socket.normalize().equals(socket) || socket.getParent()==null) throw unavailable();
        var parent=socket.getParent();
        var owner=FileSystems.getDefault().getUserPrincipalLookupService().lookupPrincipalByName(System.getProperty("user.name"));
        // Only this identity can replace the endpoint under its immediate parent.
        if(!Files.isDirectory(parent,LinkOption.NOFOLLOW_LINKS)
            || !Files.getOwner(parent,LinkOption.NOFOLLOW_LINKS).equals(owner)
            || !Files.getPosixFilePermissions(parent,LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------"))
            || !Files.getOwner(socket,LinkOption.NOFOLLOW_LINKS).equals(owner)) throw unavailable();
        int mode=(Integer)Files.getAttribute(socket,"unix:mode",LinkOption.NOFOLLOW_LINKS);
        if((mode&0170000)!=0140000 || (mode&0777)!=0600) throw unavailable();
    }

    private static void write(SocketChannel channel,Selector selector,SelectionKey key,ByteBuffer buffer,long deadline) throws IOException {
        while(buffer.hasRemaining()) {
            remaining(deadline);
            if(channel.write(buffer)==0) await(selector,key,SelectionKey.OP_WRITE,deadline);
        }
    }

    private static void read(SocketChannel channel,Selector selector,SelectionKey key,ByteBuffer buffer,long deadline) throws IOException {
        while(buffer.hasRemaining()) {
            remaining(deadline);
            int count=channel.read(buffer);
            if(count<0) throw unavailable();
            if(count==0) await(selector,key,SelectionKey.OP_READ,deadline);
        }
    }

    private static void await(Selector selector,SelectionKey key,int action,long deadline) throws IOException {
        key.interestOps(action);
        if(selector.select(Math.max(1,TimeUnit.NANOSECONDS.toMillis(remaining(deadline))))==0) remaining(deadline);
        selector.selectedKeys().clear();
    }

    private static long remaining(long deadline) {
        long time=deadline-System.nanoTime();
        if(time<=0 || Thread.currentThread().isInterrupted()) throw unavailable();
        return time;
    }

    static ResponseStatusException brokerFailure(String code) {
        return switch(code) {
            case "ZIP_STATIC_REJECTED" -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,"ZIP 未通过静态校验");
            case "BUNDLE_OUTSIDE_CONTRACT" -> new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY,"ZIP 与当前登记契约不兼容");
            case "BUNDLE_DIGEST_MISMATCH","REQUEST_INVALID" -> new ResponseStatusException(HttpStatus.BAD_REQUEST,"制品请求或摘要无效");
            default -> unavailable();
        };
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"隔离验证服务不可用，制品仍在隔离区");
    }
}
