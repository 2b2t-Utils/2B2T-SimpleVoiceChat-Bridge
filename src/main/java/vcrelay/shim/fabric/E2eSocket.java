package vcrelay.shim.fabric;

import de.maxhenkel.voicechat.api.ClientVoicechatSocket;
import de.maxhenkel.voicechat.api.RawUdpPacket;
import vcrelay.codec.CodecException;
import vcrelay.codec.Secret;
import vcrelay.codec.VoiceFrame;
import vcrelay.codec.VoicePacket;
import vcrelay.shim.RelayLink;

import java.net.SocketAddress;

// Between Simple Voice Chat and its UDP socket while voice goes through the relay: every microphone frame is sealed
// end to end before it leaves, and every sound frame opened before SVC sees it. Whatever can't be, is dropped.
final class E2eSocket implements ClientVoicechatSocket {
    private final ClientVoicechatSocket inner;

    E2eSocket(ClientVoicechatSocket inner) {
        this.inner = inner;
    }

    @Override
    public void open() throws Exception {
        inner.open();
    }

    @Override
    public void send(byte[] data, SocketAddress address) throws Exception {
        byte[] sealed = outgoing(SvcBridge.activeLink(), data);
        if (sealed != null) {
            inner.send(sealed, address);
        }
    }

    @Override
    public RawUdpPacket read() throws Exception {
        while (true) {
            RawUdpPacket raw = inner.read();
            if (raw == null) {
                return null;
            }
            byte[] received = raw.getData();
            byte[] data = incoming(SvcBridge.activeLink(), received);
            if (data == received) {
                return raw;
            }
            if (data != null) {
                return new Raw(data, raw.getTimestamp(), raw.getSocketAddress());
            }
        }
    }

    @Override
    public void close() {
        inner.close();
    }

    @Override
    public boolean isClosed() {
        return inner.isClosed();
    }

    static byte[] outgoing(RelayLink link, byte[] data) {
        Secret secret = link == null ? null : link.voiceSecret();
        if (secret == null) {
            return null;
        }
        try {
            VoiceFrame.ServerBound frame = VoiceFrame.parseServerBound(data, 0, data.length);
            VoicePacket packet = VoiceFrame.open(secret, frame.ciphertext());
            if (!(packet instanceof VoicePacket.Mic mic)) {
                return data;
            }
            byte[] sealed = link.e2e().seal(mic.sequence(), mic.whispering(), mic.opus());
            return sealed == null ? null
                    : VoiceFrame.encodeServerBound(frame.player(), secret, new VoicePacket.Mic(sealed, mic.sequence(), mic.whispering()));
        } catch (CodecException e) {
            return null;
        }
    }

    static byte[] incoming(RelayLink link, byte[] data) {
        Secret secret = link == null ? null : link.voiceSecret();
        if (secret == null) {
            return null;
        }
        try {
            VoicePacket packet = VoiceFrame.decodeClientBound(secret, data, 0, data.length);
            if (packet instanceof VoicePacket.PlayerSound sound) {
                byte[] opus = link.e2e().open(sound.sender(), sound.sequence(), sound.whispering(), sound.opus());
                return opus == null ? null : VoiceFrame.encodeClientBound(secret, new VoicePacket.PlayerSound(sound.channelId(),
                        sound.sender(), opus, sound.sequence(), sound.distance(), sound.whispering(), sound.category()));
            }
            // group and location sounds have no end-to-end keys: never played
            return packet instanceof VoicePacket.GroupSound || packet instanceof VoicePacket.LocationSound ? null : data;
        } catch (CodecException e) {
            return null;
        }
    }

    private record Raw(byte[] data, long timestamp, SocketAddress address) implements RawUdpPacket {
        @Override
        public byte[] getData() {
            return data;
        }

        @Override
        public long getTimestamp() {
            return timestamp;
        }

        @Override
        public SocketAddress getSocketAddress() {
            return address;
        }
    }
}
