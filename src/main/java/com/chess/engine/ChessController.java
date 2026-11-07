package com.chess.engine;

import java.util.List;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import java.util.HashMap;
import java.util.Map;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.Payload;


@RestController
@CrossOrigin
public class ChessController {

    @Autowired
    private SimpMessagingTemplate messagingTemplate;

    @Autowired
    private WebSocketEventListener webSocketEventListener;

    private Game game = new Game();

    // ==========================================
    // PUBLIC ACCESSOR: used by WebSocketEventListener
    // to decide whether to start an abandon timer
    // ==========================================
    public boolean isMatchActive() {
        return game.isMatchStarted();
    }

    // ==========================================
    // THE RECONNECT FIX: Link STOMP Sessions to Players
    // ==========================================
    @MessageMapping("/register")
    public void registerSession(@Payload String color, @Header("simpSessionId") String sessionId) {
        // STOMP sometimes wraps strings with literal quotes. This cleans it up.
        String cleanColor = color.replace("\"", "").trim();
        System.out.println("🔗 HANDSHAKE SUCCESS: " + cleanColor + " registered to session " + sessionId);

        webSocketEventListener.registerPlayerSession(sessionId, cleanColor);
        disarmGhostTimer(cleanColor);
    }

    // Endpoint for players to claim an identity when they open the link
    @GetMapping("/join")
    public String join(@RequestParam(required = false) String token) {
        return game.assignPlayer(token);
    }

    @GetMapping("/sync")
    public Map<String, Object> syncGameState() {
        Map<String, Object> state = new HashMap<>();
        state.put("grid", getBoardState());
        state.put("status", game.getCurrentStatus());
        state.put("whiteTime", game.getWhiteTimeRemaining());
        state.put("blackTime", game.getBlackTimeRemaining());
        state.put("moveHistory", game.getMoveHistory());
        state.put("chatHistory", game.getChatHistory());
        state.put("matchStarted", game.isMatchStarted());
        state.put("matchEnded", game.hasMatchEnded());
        // Tell the client whose turn it is so the correct clock ticks
        state.put("currentTurn", game.getCurrentTurn().toString());
        // Per-player state for post-game rematch/new-game flow
        state.put("whiteWantsRematch", game.getWhiteWantsRematch());
        state.put("blackWantsRematch", game.getBlackWantsRematch());
        state.put("whiteReady", game.isWhiteReady());
        state.put("blackReady", game.isBlackReady());
        // Abort timer state for reconnection recovery
        state.put("abortTimer", game.getAbortTimerState());
        // Rematch state machine for reconnection recovery
        state.put("rematchState", game.getRematchState());
        state.put("whiteToken", game.getWhiteToken());
        state.put("blackToken", game.getBlackToken());
        state.put("rematchCount", game.getRematchCount());
        return state;
    }

    // Endpoint for the Ready Button
    @GetMapping("/ready")
    public String playerReady(@RequestParam String color) {
        // If match has ended, use the rematch opt-in mechanism
        if (game.hasMatchEnded()) {
            playerRematch(color);
            return "OK";
        }

        // Normal pre-game ready behavior
        boolean isStarting = game.setPlayerReady(color);

        if (isStarting) {
            broadcastStart();
        }

        return "OK";
    }

    // Endpoint for player-specific Rematch/New-Game opt-in
    @GetMapping("/rematch")
    public Map<String, Object> playerRematch(@RequestParam String color) {
        game.setMessagingTemplate(messagingTemplate);
        Map<String, Object> result = game.requestRematch(color);
        if (Boolean.TRUE.equals(result.get("matchStarted"))) {
            broadcastStart();
        } else if (Boolean.TRUE.equals(result.get("success")) && !Boolean.TRUE.equals(result.get("alreadyPending"))) {
            broadcastRematchRequested();
        }
        return result;
    }

    @GetMapping("/rematch/request")
    public Map<String, Object> requestRematchEndpoint(@RequestParam String color) {
        return playerRematch(color);
    }

    @GetMapping("/rematch/accept")
    public Map<String, Object> acceptRematchEndpoint(@RequestParam String color) {
        game.setMessagingTemplate(messagingTemplate);
        boolean accepted = game.acceptRematch(color);
        Map<String, Object> result = new HashMap<>();
        result.put("success", accepted);
        result.put("matchStarted", accepted);
        if (accepted) {
            broadcastStart();
        }
        result.put("rematchState", game.getRematchState());
        return result;
    }

    @GetMapping("/rematch/decline")
    public Map<String, Object> declineRematchEndpoint(@RequestParam String color) {
        boolean declined = game.declineRematch(color);
        Map<String, Object> result = new HashMap<>();
        result.put("success", declined);
        if (declined) {
            broadcastRematchDeclined(color);
        }
        result.put("rematchState", game.getRematchState());
        return result;
    }

    @GetMapping("/rematch/cancel")
    public Map<String, Object> cancelRematchEndpoint(@RequestParam String color) {
        boolean cancelled = game.cancelRematch(color);
        Map<String, Object> result = new HashMap<>();
        result.put("success", cancelled);
        if (cancelled) {
            broadcastRematchCancelled(color);
        }
        result.put("rematchState", game.getRematchState());
        return result;
    }

    // Endpoint for Resign / Abort
    @GetMapping("/action")
    public String playerAction(@RequestParam String action, @RequestParam String color) {
        disarmGhostTimer(color);

        // game.resign() / game.abort() both call endMatch() internally
        String status = "RESIGN".equals(action) ? game.resign(color) : game.abort();

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "MOVE");
        payload.put("status", status);
        payload.put("grid", getBoardState());
        payload.put("pieceCode", "");
        payload.put("startX", 0); payload.put("startY", 0);
        payload.put("endX", 0); payload.put("endY", 0);
        payload.put("whiteTime", game.getWhiteTimeRemaining());
        payload.put("blackTime", game.getBlackTimeRemaining());
        payload.put("abortTimer", game.getAbortTimerState());

        game.addMoveToHistory(payload);
        messagingTemplate.convertAndSend("/topic/game", (Object) payload);
        return status;
    }

    @GetMapping("/validMoves")
    public List<int[]> getValidMoves(@RequestParam int startX, @RequestParam int startY) {
        return game.getValidMoves(startX, startY);
    }

    @GetMapping("/move")
    public String movePiece(@RequestParam int startX, @RequestParam int startY,
                            @RequestParam int endX, @RequestParam int endY,
                            @RequestParam(required = false) String promotion,
                            @RequestParam String pieceCode) {

        // Disarm the ghost bomb so making a move counts as being active
        if (pieceCode != null && !pieceCode.isEmpty()) {
            String activeColor = pieceCode.startsWith("w") ? "WHITE" : "BLACK";
            disarmGhostTimer(activeColor);
        }

        // game.playerMove() now guards against !matchStarted internally
        String status = game.playerMove(startX, startY, endX, endY, promotion);

        if (!status.contains("ERROR")) {
            // If match ended (checkmate, draw, etc.), cancel any abort timers.
            // Note: first-move auto-abort state progression is handled internally by game.playerMove().
            if (!game.isMatchStarted() || game.hasMatchEnded()) {
                game.cancelAbortTimer();
            }

            Map<String, Object> payload = new HashMap<>();
            payload.put("type", "MOVE");
            payload.put("status", status);
            payload.put("grid", getBoardState());
            payload.put("pieceCode", pieceCode);
            payload.put("startX", startX);
            payload.put("startY", startY);
            payload.put("endX", endX);
            payload.put("endY", endY);
            payload.put("promotion", promotion);
            payload.put("whiteTime", game.getWhiteTimeRemaining());
            payload.put("blackTime", game.getBlackTimeRemaining());
            // Tell clients whose turn it is now so the correct clock starts ticking
            payload.put("currentTurn", game.getCurrentTurn().toString());
            payload.put("abortTimer", game.getAbortTimerState());

            game.addMoveToHistory(payload);
            messagingTemplate.convertAndSend("/topic/game", (Object) payload);
        }

        return status;
    }

    @GetMapping("/reset")
    public String reset() {
        game.resetGame();

        Map<String, String> payload = new HashMap<>();
        payload.put("type", "RESET");
        messagingTemplate.convertAndSend("/topic/game", payload);

        return "Reset successful";
    }

    // Arcade Cabinet Reset — wipes seats and board, kicks everyone to refresh
    @GetMapping("/leave")
    public String leaveTable() {
        game.clearSeats();
        game.resetGame();

        Map<String, String> payload = new HashMap<>();
        payload.put("type", "KICK");
        messagingTemplate.convertAndSend("/topic/game", payload);

        return "Table Cleared";
    }

    // Player-Specific Exit for pre-match readiness & waiting screens
    // Releases ONLY the departing player's seat and token without resetting the game or kicking opponent
    @GetMapping("/player/leave")
    public Map<String, Object> leaveSeat(@RequestParam(required = false) String token, @RequestParam String color) {
        if (token == null || token.trim().isEmpty()) {
            Map<String, Object> response = new HashMap<>();
            response.put("success", false);
            response.put("error", "Token is required");
            response.put("color", color);
            return response;
        }
        disarmGhostTimer(color);
        boolean released = game.releasePlayerSeat(token.trim(), color);
        Map<String, Object> response = new HashMap<>();
        response.put("success", released);
        response.put("color", color);
        return response;
    }

    // ==========================================
    // ABANDONMENT: Award win to remaining player
    // ==========================================
    public void handleAbandonment(String droppedColor) {
        if (!game.isMatchStarted()) {
            System.out.println("Match is already over. Ignoring abandonment for " + droppedColor);
            return;
        }

        // Force the backend to officially end the match
        game.resign(droppedColor);

        String winner = droppedColor.equals("WHITE") ? "Black" : "White";
        String status = droppedColor + " ABANDONED. " + winner + " wins!";
        game.setCurrentStatus(status);

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "MOVE");
        payload.put("status", status);
        payload.put("grid", getBoardState());
        payload.put("pieceCode", "");
        payload.put("startX", 0); payload.put("startY", 0);
        payload.put("endX", 0); payload.put("endY", 0);
        payload.put("whiteTime", game.getWhiteTimeRemaining());
        payload.put("blackTime", game.getBlackTimeRemaining());

        game.addMoveToHistory(payload);
        messagingTemplate.convertAndSend("/topic/game", (Object) payload);
    }

    // Board state snapshot helper
    @GetMapping("/board")
    public String[][] getBoardState() {
        String[][] grid = new String[8][8];

        for (int i = 0; i < 8; i++) {
            for (int j = 0; j < 8; j++) {
                Piece p = game.getBoard().getBox(i, j).getPiece();

                if (p == null) {
                    grid[i][j] = "";
                } else {
                    String color = p.getColor() == Color.WHITE ? "w" : "b";
                    String type;

                    switch (p) {
                        case King king     -> type = "K";
                        case Queen queen   -> type = "Q";
                        case Rook rook     -> type = "R";
                        case Bishop bishop -> type = "B";
                        case Knight knight -> type = "N";
                        case Pawn pawn     -> type = "P";
                        default            -> type = "";
                    }

                    grid[i][j] = color + type;
                }
            }
        }
        return grid;
    }

    // Endpoint for the frontend to trigger a timeout check
    @GetMapping("/timeout")
    public String triggerTimeout() {
        String status = game.checkTimeout();

        if (status.contains("TIME_OUT")) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("type", "MOVE");
            payload.put("status", status);
            payload.put("grid", getBoardState());
            payload.put("pieceCode", "");
            payload.put("startX", 0); payload.put("startY", 0);
            payload.put("endX", 0); payload.put("endY", 0);
            payload.put("whiteTime", game.getWhiteTimeRemaining());
            payload.put("blackTime", game.getBlackTimeRemaining());

            game.addMoveToHistory(payload);
            messagingTemplate.convertAndSend("/topic/game", (Object) payload);
        }

        return status;
    }

    // ==========================================
    // GHOST BOMB DISARMER
    // ==========================================
    private void disarmGhostTimer(String color) {
        if (color == null) return;

        java.util.concurrent.ScheduledFuture<?> activeTimer =
                WebSocketEventListener.disconnectTimers.remove(color.toUpperCase());

        if (activeTimer != null) {
            activeTimer.cancel(true);
            System.out.println("🛡️ GHOST BOMB DISARMED: Canceled lingering disconnect timer for " + color);

            Map<String, String> reconnectPayload = new HashMap<>();
            reconnectPayload.put("type", "RECONNECT_SUCCESS");
            reconnectPayload.put("color", color.toUpperCase());
            messagingTemplate.convertAndSend("/topic/game", (Object) reconnectPayload);
        }
    }

    // Helper: broadcast START message
    private void broadcastStart() {
        // Start the authoritative 15-second abort timer for White
        game.startAbortTimer(messagingTemplate);

        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "START");
        payload.put("currentTurn", game.getCurrentTurn().toString());
        payload.put("grid", getBoardState());
        payload.put("whiteTime", game.getWhiteTimeRemaining());
        payload.put("blackTime", game.getBlackTimeRemaining());
        payload.put("moveHistory", game.getMoveHistory());
        payload.put("matchStarted", true);
        payload.put("abortTimer", game.getAbortTimerState());
        payload.put("whiteToken", game.getWhiteToken());
        payload.put("blackToken", game.getBlackToken());
        payload.put("isRematch", game.getRematchCount() > 0);
        payload.put("rematchCount", game.getRematchCount());
        messagingTemplate.convertAndSend("/topic/game", (Object) payload);
    }

    // Helper: broadcast rematch state update
    private void broadcastRematchState() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "REMATCH_STATE");
        payload.put("whiteWantsRematch", game.getWhiteWantsRematch());
        payload.put("blackWantsRematch", game.getBlackWantsRematch());
        messagingTemplate.convertAndSend("/topic/game", (Object) payload);
    }

    private void broadcastRematchRequested() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "REMATCH_REQUESTED");
        payload.put("rematchState", game.getRematchState());
        messagingTemplate.convertAndSend("/topic/game", (Object) payload);
    }

    private void broadcastRematchDeclined(String declinedBy) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "REMATCH_DECLINED");
        payload.put("declinedBy", declinedBy);
        payload.put("rematchState", game.getRematchState());
        messagingTemplate.convertAndSend("/topic/game", (Object) payload);
    }

    private void broadcastRematchCancelled(String cancelledBy) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("type", "REMATCH_CANCELLED");
        payload.put("cancelledBy", cancelledBy);
        payload.put("rematchState", game.getRematchState());
        messagingTemplate.convertAndSend("/topic/game", (Object) payload);
    }

    public Game getGame() {
        return game;
    }

    public void setMessagingTemplate(SimpMessagingTemplate messagingTemplate) {
        this.messagingTemplate = messagingTemplate;
    }

    // ==========================================
    // IN-GAME CHAT SYSTEM
    // ==========================================
    @MessageMapping("/chat")
    public void handleChat(Map<String, String> payload) {
        // Disarm ghost timer — chatting counts as being active
        disarmGhostTimer(payload.get("sender"));

        payload.put("type", "CHAT");
        // Persist chat message to game history
        Map<String, Object> chatRecord = new HashMap<>(payload);
        game.addChatToHistory(chatRecord);
        messagingTemplate.convertAndSend("/topic/game", (Object) payload);
    }
}
