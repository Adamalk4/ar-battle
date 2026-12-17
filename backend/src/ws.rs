//! WebSocket transport layer.
//!
//! Thin on purpose: it owns the socket, splits it into a send/receive half, and routes
//! inbound JSON to [`AppState`]. All game rules live in `state.rs`, so this file never
//! decides damage, score or match outcome.
//!
//! `create_room` and `join_room` are handled here (not in `AppState::handle`) because they
//! need the connection's send channel, which only exists at this layer.

use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::State;
use axum::response::Response;
use futures::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::sync::mpsc;

use crate::state::{AppState, ConnContext};

/// `GET /ws` — upgrades the connection and runs the match session.
pub async fn ws_handler(ws: WebSocketUpgrade, State(state): State<AppState>) -> Response {
    ws.on_upgrade(move |socket| handle_socket(socket, state))
}

async fn handle_socket(socket: WebSocket, state: AppState) {
    let (mut sink, mut stream) = socket.split();
    let (tx, mut rx) = mpsc::unbounded_channel::<String>();

    // Pump everything the room pushes for this player onto the socket.
    let forward = tokio::spawn(async move {
        while let Some(text) = rx.recv().await {
            if sink.send(Message::Text(text.into())).await.is_err() {
                break;
            }
        }
    });

    let mut ctx = ConnContext::default();

    while let Some(Ok(message)) = stream.next().await {
        match message {
            Message::Text(text) => {
                let value: Value = match serde_json::from_str(&text) {
                    Ok(v) => v,
                    Err(err) => {
                        tracing::debug!(%err, "ignoring malformed frame");
                        continue;
                    }
                };

                let msg_type = value.get("type").and_then(Value::as_str).unwrap_or("");
                match msg_type {
                    "create_room" => {
                        let name = value
                            .get("name")
                            .and_then(Value::as_str)
                            .unwrap_or("Player")
                            .to_string();
                        state.create_room(&mut ctx, name, tx.clone()).await;
                    }

                    "join_room" => {
                        let code = value
                            .get("room")
                            .and_then(Value::as_str)
                            .unwrap_or("")
                            .trim()
                            .to_uppercase();
                        let name = value
                            .get("name")
                            .and_then(Value::as_str)
                            .unwrap_or("Player")
                            .to_string();

                        if code.is_empty() {
                            let _ = tx.send(
                                json!({
                                    "type": "error",
                                    "code": "bad_request",
                                    "message": "missing room code",
                                })
                                .to_string(),
                            );
                        } else {
                            state.join_room(&mut ctx, code, name, tx.clone()).await;
                        }
                    }

                    _ => state.handle(&mut ctx, value).await,
                }
            }

            Message::Close(_) => break,
            // Binary frames and keep-alives are not part of the protocol.
            Message::Binary(_) | Message::Ping(_) | Message::Pong(_) => {}
        }
    }

    // Socket closed: free the slot and end any live match fairly.
    state.leave_room(&mut ctx).await;
    forward.abort();
}