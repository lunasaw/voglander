package io.github.lunasaw.voglander.web.config;

import static io.github.lunasaw.zlm.entity.ServerResponse.success;
import static org.junit.jupiter.api.Assertions.*;

import java.io.File;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.alibaba.fastjson2.JSON;
import io.github.lunasaw.zlm.config.ZlmNode;
import io.github.lunasaw.zlm.entity.*;
import io.github.lunasaw.zlm.entity.req.MediaReq;
import io.github.lunasaw.zlm.entity.req.SnapshotReq;
import io.github.lunasaw.zlm.entity.rtp.*;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

/** In-process replacement for the external SDK. Only typed SDK objects cross this boundary. */
final class SyntheticZlmNode implements Answer<Object> {
    private final ZlmNode node;
    private final URI address;
    private final String stream;
    private final Path temporary;
    private final List<String> calls = new ArrayList<>();
    private final Map<String, Object> sources = new HashMap<>();
    private final List<String> keepers = new ArrayList<>();
    private String recording;
    private String rtpStream;
    private boolean loggedIn;
    private boolean paused;

    SyntheticZlmNode(ZlmNode node, String stream, Path temporary) {
        this.node = node;
        this.address = URI.create(node.getHost());
        this.stream = stream;
        this.temporary = temporary;
    }

    void checkDispatch(String handler) {
        var expected = switch (handler) {
            case "getVersionByNode" -> List.of("getVersion");
            case "getMediaListByNode" -> List.of("getMediaList");
            case "getSnapUrl" -> List.of("getSnap");
            case "getAllNodes" -> List.of();
            default -> List.of(handler);
        };
        assertEquals(expected, calls, handler);
        calls.clear();
    }

    void checkFinalState() {
        assertTrue(sources.isEmpty());
        assertTrue(keepers.isEmpty());
        assertNull(recording);
        assertNull(rtpStream);
        assertFalse(paused);
        assertFalse(loggedIn);
    }

    @Override
    public Object answer(InvocationOnMock invocation) throws Exception {
        String op = invocation.getMethod().getName();
        Object[] args = invocation.getArguments();
        calls.add(op);
        assertEquals(node.getHost(), args[0], op);
        assertEquals("deleteWebrtc".equals(op) ? stream : node.getSecret(), args[1], op);
        Object value = args.length > 2 ? args[2] : null;
        if (value instanceof MediaReq media) {
            assertEquals(stream, media.getStream(), op);
            assertEquals("live", media.getApp(), op);
        }
        return switch (op) {
            case "getApiList" -> success(List.of("/index/api/listRtpServer", "/index/api/listRtpSender"));
            case "getVersion" -> {
                var version = new Version();
                version.setBranchName(stream);
                version.setCommitHash("abc123");
                version.setBuildTime("2026-01-01");
                yield success(version);
            }
            case "getServerConfig" -> {
                var config = new ServerNodeConfig();
                config.setGeneralMediaServerId(stream);
                config.setHttpPort(String.valueOf(address.getPort()));
                config.setRtspPort("554");
                config.setRtmpPort("1935");
                yield success(List.of(config));
            }
            case "setServerConfig" -> {
                assertEquals("2000", ((Map<?, ?>) value).get("general.maxStreamWaitMS"));
                yield success(stream);
            }
            case "getThreadsLoad", "getWorkThreadsLoad" -> {
                var load = new ThreadLoad();
                load.setLoad("1");
                load.setDelay("1");
                yield success(List.of(load));
            }
            case "getStatistic" -> {
                var stats = new ImportantObjectNum();
                stats.setFrame(0);
                stats.setRtpPacket(0);
                stats.setTcpSession(0);
                stats.setUdpSession(0);
                yield success(stats);
            }
            case "login", "logout" -> {
                assertEquals(loggedIn, "logout".equals(op));
                loggedIn = !loggedIn;
                yield success(stream);
            }
            case "getMediaList" -> {
                var request = (MediaReq) value;
                var data = new MediaData();
                data.setApp(request.getApp());
                data.setSchema(request.getSchema());
                data.setStream(request.getStream());
                data.setVhost(request.getVhost());
                yield success(List.of(data));
            }
            case "getMediaInfo" -> success(new MediaInfo());
            case "getMediaPlayerList" -> success(new MediaPlayer());
            case "isMediaOnline" -> {
                var status = new MediaOnlineStatus();
                status.setCode(0);
                status.setOnline(stream.equals(((MediaReq) value).getStream()));
                yield status;
            }
            case "getPlaybackUrls" -> {
                var request = (MediaReq) value;
                var play = new PlayUrl();
                String path = "/" + request.getApp() + "/" + request.getStream();
                play.setRtsp("rtsp://" + address.getHost() + ":554" + path);
                play.setRtmp("rtmp://" + address.getHost() + ":1935" + path);
                yield success(play);
            }
            case "addStreamProxy" -> add("proxy", ((StreamProxyItem) value).getKey(), value);
            case "addStreamPusherProxy" -> add("pusher", ((StreamPusherItem) value).getKey(), value);
            case "addFFmpegSource" -> add("ffmpeg", ((StreamFfmpegItem) value).getKey(), value);
            case "listStreamProxy" -> success(List.of(sources.get("proxy")));
            case "listStreamPusherProxy" -> success(List.of(sources.get("pusher")));
            case "listFFmpegSource" -> success(List.of(sources.get("ffmpeg")));
            case "delStreamProxy" -> remove("proxy", value);
            case "delStreamPusherProxy" -> remove("pusher", value);
            case "delFFmpegSource" -> remove("ffmpeg", value);
            case "getProxyInfo", "getProxyPusherInfo" -> {
                var entry = sources.get(op.equals("getProxyInfo") ? "proxy" : "pusher");
                var key = new StreamKey();
                key.setKey(entry instanceof StreamProxyItem proxy ? proxy.getKey() : ((StreamPusherItem) entry).getKey());
                assertEquals(key.getKey(), ((Map<?, ?>) value).get("key"));
                yield success(JSON.toJSONString(key));
            }
            case "getMp4RecordFile" -> {
                var file = new Mp4RecordFile();
                file.setPaths(List.of(((MediaReq) value).getStream() + ".mp4"));
                yield success(file);
            }
            case "deleteRecordDirectory" -> {
                var directory = new DeleteRecordDirectory();
                directory.setCode(0);
                directory.setData((String) ((Map<?, ?>) value).get("stream"));
                yield directory;
            }
            case "startRecord", "isRecording", "stopRecord" -> {
                if (op.equals("startRecord")) {
                    assertNull(recording);
                    recording = ((MediaReq) value).getStream();
                }
                assertEquals(recording, ((MediaReq) value).getStream());
                var result = success(recording);
                if (op.equals("stopRecord")) recording = null;
                yield result;
            }
            case "getRtpInfo" -> {
                var info = new RtpInfoResult();
                info.setCode(0);
                info.setExist(stream.equals(value));
                info.setLocalPort(21002);
                yield info;
            }
            case "startSendRtp", "startSendRtpPassive", "startSendRtpTalk" -> {
                var sender = new StartSendRtpResult();
                sender.setCode("0");
                sender.setLocalPort("21002");
                yield sender;
            }
            case "listRtpSender" -> success(List.of(((MediaReq) value).getStream()));
            case "listRtpServer" -> success(List.of(server(21001), server(21002)));
            case "openRtpServer", "openRtpServerMultiplex", "connectRtpServer" -> {
                var result = new OpenRtpServerResult();
                result.setCode("0");
                if (value instanceof OpenRtpServerReq request) {
                    rtpStream = request.getStreamId();
                    result.setPort(String.valueOf(request.getPort()));
                } else {
                    assertEquals(stream, ((ConnectRtpServerReq) value).getStreamId());
                    result.setPort("21001");
                }
                yield result;
            }
            case "closeRtpServer" -> {
                var result = new CloseRtpServerResult();
                result.setCode("0");
                result.setHit(value.equals(rtpStream) ? "1" : "0");
                rtpStream = null;
                yield result;
            }
            case "pauseRtpCheck", "resumeRtpCheck" -> {
                assertEquals(paused, op.equals("resumeRtpCheck"));
                paused = !paused;
                yield success(value);
            }
            case "addWebrtcRoomKeeper" -> {
                keepers.add((String) ((Map<?, ?>) value).get("id"));
                yield success(stream);
            }
            case "delWebrtcRoomKeeper" -> {
                assertTrue(keepers.remove(value));
                yield success(value);
            }
            case "listWebrtcRoomKeepers" -> success(List.copyOf(keepers));
            case "listWebrtcRooms" -> success(List.of(stream));
            case "webrtc", "whep", "whip" -> {
                assertEquals(stream, ((Map<?, ?>) value).get("stream"));
                yield args[3];
            }
            case "searchOnvifDevice" -> success(List.of(value + ".1"));
            case "getOnvifStreamUrl" -> success("rtsp://" + URI.create((String) value).getHost() + "/live/" + stream);
            case "getAllSession" -> success(List.of());
            case "getSnap" -> {
                var filename = Path.of(((SnapshotReq) value).getSavePath()).getFileName();
                yield Files.writeString(temporary.resolve(filename), stream).toString();
            }
            case "downloadFile", "downloadBin" -> ((File) args[args.length - 1]).getAbsolutePath();
            case "addProbe" -> {
                assertEquals(300, args[3]);
                yield success(stream);
            }
            case "closeStream", "closeStreams", "broadcastMessage", "loadMP4File", "startMultiMp4Publish",
                "stopMultiMp4Publish", "seekRecordStamp", "setRecordSpeed", "getMp4RecordSummary",
                "startRecordTask", "stopSendRtp", "updateRtpServerSSRC", "restartServer", "kickSessions",
                "kickSession", "deleteSnapDirectory", "stackReset", "stackStart", "stackStop",
                "getStorageSpace", "getWebrtcProxyPlayerInfo", "deleteWebrtc" -> success(stream);
            default -> throw new AssertionError(op);
        };
    }

    private ServerResponse<StreamKey> add(String type, String id, Object source) {
        assertEquals(stream, id);
        assertNull(sources.put(type, source));
        var key = new StreamKey();
        key.setKey(id);
        return success(key);
    }

    private ServerResponse<StreamKey.StringDelFlag> remove(String type, Object key) {
        assertEquals(stream, key);
        var deleted = new StreamKey.StringDelFlag();
        deleted.setFlag(Boolean.toString(sources.remove(type) != null));
        return success(deleted);
    }

    private RtpServer server(int port) {
        var server = new RtpServer();
        server.setStreamId(stream);
        server.setPort(String.valueOf(port));
        return server;
    }
}
