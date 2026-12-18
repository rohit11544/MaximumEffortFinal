import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Grow #22 — Social chat skim (rooms, post, history).
 * Full reference: MaximumEffort/SocialChat/ (sessions, offline buffer, receipts).
 *
 *   javac SocialChat.java && java SocialChat
 */

class ChatMessage {
    final String id;
    final String roomId;
    final String senderId;
    final String text;

    ChatMessage(String roomId, String senderId, String text) {
        this.id = "M-" + UUID.randomUUID().toString().substring(0, 8);
        this.roomId = roomId;
        this.senderId = senderId;
        this.text = text;
    }
}

class ChatRoom {
    final String roomId;
    private final Set<String> memberIds = new HashSet<>();
    private final List<ChatMessage> messages = new ArrayList<>();
    private final ReentrantLock lock = new ReentrantLock();

    ChatRoom(String roomId) {
        this.roomId = roomId;
    }

    void addMember(String userId) {
        lock.lock();
        try {
            memberIds.add(userId);
        } finally {
            lock.unlock();
        }
    }

    boolean isMember(String userId) {
        lock.lock();
        try {
            return memberIds.contains(userId);
        } finally {
            lock.unlock();
        }
    }

    void post(ChatMessage message) {
        lock.lock();
        try {
            messages.add(message);
        } finally {
            lock.unlock();
        }
    }

    List<ChatMessage> recent(int limit) {
        lock.lock();
        try {
            if (messages.isEmpty()) {
                return Collections.emptyList();
            }
            int from = Math.max(0, messages.size() - limit);
            return new ArrayList<>(messages.subList(from, messages.size()));
        } finally {
            lock.unlock();
        }
    }
}

class ChatService {
    private final Map<String, ChatRoom> rooms = new ConcurrentHashMap<>();

    ChatRoom createRoom(String roomId) {
        ChatRoom room = new ChatRoom(roomId);
        rooms.put(roomId, room);
        return room;
    }

    ChatRoom room(String roomId) {
        ChatRoom room = rooms.get(roomId);
        if (room == null) {
            throw new IllegalArgumentException("unknown room: " + roomId);
        }
        return room;
    }

    ChatMessage send(String roomId, String senderId, String text) {
        ChatRoom room = room(roomId);
        if (!room.isMember(senderId)) {
            throw new IllegalStateException("not a member: " + senderId);
        }
        ChatMessage message = new ChatMessage(roomId, senderId, text);
        room.post(message);
        return message;
    }

    List<ChatMessage> history(String roomId, int limit) {
        return room(roomId).recent(limit);
    }
}

public class SocialChat {
    public static void main(String[] args) {
        ChatService chat = new ChatService();
        ChatRoom general = chat.createRoom("general");
        general.addMember("alice");
        general.addMember("bob");

        chat.send("general", "alice", "Hey team");
        chat.send("general", "bob", "Hi Alice");

        for (ChatMessage m : chat.history("general", 10)) {
            System.out.println(m.senderId + ": " + m.text);
        }
    }
}

/*
 * --- MVP (skim) ---
 * ChatService → ChatRoom per id: members + append-only messages; send checks membership; recent(limit).
 * Per-room lock; CHM for room lookup only.
 *
 * --- Interview extensions (verbal) ---
 * 1:1 room id = canonical pair; UserSession + Observer push; offline queue flush on connect;
 * per-recipient receipts (not one status on shared Message). See MaximumEffort/SocialChat/ + HLD doc.
 */
