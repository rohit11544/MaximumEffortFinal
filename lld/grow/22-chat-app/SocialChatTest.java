public class SocialChatTest {
    public static void main(String[] args) {
        ChatService chat = new ChatService();
        ChatRoom r = chat.createRoom("r1");
        r.addMember("u1");
        chat.send("r1", "u1", "hello");
        if (chat.history("r1", 5).size() != 1) {
            throw new AssertionError("history size");
        }
        try {
            chat.send("r1", "u2", "nope");
            throw new AssertionError("expected non-member send to fail");
        } catch (IllegalStateException expected) {
            // ok
        }
        SocialChat.main(new String[0]);
        System.out.println("22-chat-app: ok");
    }
}
