import java.net.InetSocketAddress;
import java.net.Socket;

public final class TcpProbe {
    public static void main(String[] args) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(args[0], Integer.parseInt(args[1])), 2000);
        }
    }
}
