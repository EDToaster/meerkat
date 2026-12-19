package com.tailscale.mclink.fakevoice;

/** Has the members of Simple Voice Chat's main class that {@code VoiceChatDetector} reads. */
public final class Voicechat {
    public static ServerVoiceEvents SERVER;

    private Voicechat() {}

    public static final class ServerVoiceEvents {
        private final Server server;

        public ServerVoiceEvents(Server server) {
            this.server = server;
        }

        public Server getServer() {
            return server;
        }
    }

    public static final class Server {
        private final int port;

        public Server(int port) {
            this.port = port;
        }

        public int getPort() {
            return port;
        }
    }
}
