// QQ Music's shared app QR channel over MQTT 5/WSS, following qq-music-api 3.3.3.
use std::time::{Duration, Instant};

use bytes::BytesMut;
use futures_util::{SinkExt, StreamExt};
use rumqttc::v5::mqttbytes::v5::{
    Connect, ConnectProperties, ConnectReturnCode, Filter, Packet, PingReq, PubAck, Publish, Subscribe,
    SubscribeProperties, SubscribeReasonCode,
};
use rumqttc::v5::mqttbytes::{Error as PacketError, QoS};
use rustls_platform_verifier::BuilderVerifierExt;
use serde_json::Value;
use tokio_tungstenite::tungstenite::{
    Error as SocketError, Message, client::IntoClientRequest, error::TlsError, protocol::WebSocketConfig,
};
use tokio_tungstenite::{MaybeTlsStream, WebSocketStream};

use crate::{LoginState, OmniError};

const MAX_PACKET: u32 = 64 * 1024;
const HANDSHAKE: Duration = Duration::from_secs(20);
const RECONNECT: Duration = Duration::from_secs(8);
type Socket = WebSocketStream<MaybeTlsStream<tokio::net::TcpStream>>;

pub enum Poll {
    Status(LoginState),
    Authorized(Value),
}

pub struct Session {
    id: String,
    connection: Option<Connection>,
    topic: String,
    expires: Instant,
    ping_at: Instant,
    state: LoginState,
    authorization: Option<Value>,
}

impl Session {
    pub async fn open(id: &str, expires: Instant) -> Result<Self, OmniError> {
        let mut attempt = 0;
        loop {
            let result = tokio::time::timeout(HANDSHAKE, Self::subscribe(id, expires))
                .await
                .map_err(|_| OmniError::Response("QQ sign-in subscription timed out".into()));
            match result {
                Ok(Ok(session)) => return Ok(session),
                Ok(Err(err)) if attempt == 0 && is_transient_disconnect(&err) => {
                    attempt += 1;
                    tokio::time::sleep(Duration::from_millis(400)).await;
                }
                Ok(Err(err)) => return Err(err),
                Err(err) => return Err(err),
            }
        }
    }

    async fn subscribe(id: &str, expires: Instant) -> Result<Self, OmniError> {
        let topic = format!("management.qrcode_login/{id}");
        let mut session = Self {
            id: id.to_owned(),
            connection: None,
            topic,
            expires,
            ping_at: Instant::now(),
            state: LoginState::Waiting,
            authorization: None,
        };
        session.reconnect().await?;
        Ok(session)
    }

    // Re-open the MQTT/WSS channel and re-subscribe to the same QR topic (Android aborts sockets when backgrounded).
    async fn reconnect(&mut self) -> Result<(), OmniError> {
        let mut connection = Connection::open(&self.id).await?;
        connection
            .send(Packet::Subscribe(Subscribe {
                pkid: 1,
                filters: vec![Filter::new(&self.topic, QoS::AtMostOnce)],
                properties: Some(SubscribeProperties {
                    user_properties: vec![
                        ("authorization".into(), "tmelogin".into()),
                        ("pubsub".into(), "unicast".into()),
                    ],
                    id: None,
                }),
            }))
            .await?;
        loop {
            match connection.next().await? {
                Packet::SubAck(ack)
                    if ack.pkid == 1 && ack.return_codes == [SubscribeReasonCode::Success(QoS::AtMostOnce)] =>
                {
                    self.connection = Some(connection);
                    self.ping_at = Instant::now();
                    return Ok(());
                }
                Packet::SubAck(_) => return Err(OmniError::Response("QQ sign-in subscription rejected".into())),
                Packet::Publish(event) => self.accept_on(&mut connection, event).await?,
                Packet::Disconnect(_) => return Err(OmniError::Response("QQ sign-in connection closed".into())),
                _ => {}
            }
        }
    }

    pub async fn poll(&mut self) -> Result<Poll, OmniError> {
        if Instant::now() >= self.expires {
            return Ok(Poll::Status(LoginState::Expired));
        }
        if let Some(payload) = &self.authorization {
            return Ok(Poll::Authorized(payload.clone()));
        }
        if self.connection.is_none() {
            match tokio::time::timeout(RECONNECT, self.reconnect()).await {
                Ok(Ok(())) => {
                    if let Some(payload) = &self.authorization {
                        return Ok(Poll::Authorized(payload.clone()));
                    }
                }
                Ok(Err(err)) if is_transient_disconnect(&err) => {
                    return Ok(Poll::Status(self.state.clone()));
                }
                Err(_) => {
                    return Ok(Poll::Status(self.state.clone()));
                }
                Ok(Err(err)) => return Err(err),
            }
        }
        if self.ping_at.elapsed() >= Duration::from_secs(30) {
            let send_result = match self.connection.as_mut() {
                Some(connection) => connection.send(Packet::PingReq(PingReq)).await,
                None => return Ok(Poll::Status(self.state.clone())),
            };
            match send_result {
                Ok(()) => self.ping_at = Instant::now(),
                Err(err) if is_transient_disconnect(&err) => {
                    self.connection = None;
                    return Ok(Poll::Status(self.state.clone()));
                }
                Err(err) => return Err(err),
            }
        }
        let until = tokio::time::Instant::now() + Duration::from_secs(1);
        loop {
            let next_result = {
                let Some(connection) = self.connection.as_mut() else {
                    break;
                };
                tokio::time::timeout_at(until, connection.next()).await
            };
            let Ok(packet) = next_result else {
                break;
            };
            match packet {
                Ok(Packet::Publish(event)) => {
                    if let Some(mut connection) = self.connection.take() {
                        let accept_result = self.accept_on(&mut connection, event).await;
                        self.connection = Some(connection);
                        if let Err(err) = accept_result {
                            if is_transient_disconnect(&err) {
                                self.connection = None;
                            } else {
                                return Err(err);
                            }
                        }
                    }
                    if let Some(payload) = &self.authorization {
                        return Ok(Poll::Authorized(payload.clone()));
                    }
                    return Ok(Poll::Status(self.state.clone()));
                }
                Ok(Packet::Disconnect(_)) => {
                    self.connection = None;
                    return Ok(Poll::Status(self.state.clone()));
                }
                Ok(_) => {}
                Err(err) if is_transient_disconnect(&err) => {
                    self.connection = None;
                    return Ok(Poll::Status(self.state.clone()));
                }
                Err(err) => return Err(err),
            }
        }
        Ok(Poll::Status(self.state.clone()))
    }

    async fn accept_on(&mut self, connection: &mut Connection, event: Publish) -> Result<(), OmniError> {
        if event.topic.as_ref() != self.topic.as_bytes() {
            return Err(OmniError::Response("QQ sign-in event topic differs".into()));
        }
        match event.qos {
            QoS::AtLeastOnce => connection.send(Packet::PubAck(PubAck::new(event.pkid, None))).await?,
            QoS::ExactlyOnce => return Err(OmniError::Response("QQ sign-in event QoS differs".into())),
            QoS::AtMostOnce => {}
        }
        let kind = event.properties.as_ref().and_then(|properties| {
            properties.user_properties.iter().find(|(key, _)| key == "type").map(|(_, value)| value.as_str())
        });
        match kind {
            Some("scanned") => self.state = LoginState::Scanned,
            Some("cookies") => {
                let payload = serde_json::from_slice(&event.payload)
                    .map_err(|_| OmniError::Response("QQ sign-in event payload is malformed".into()))?;
                self.authorization = Some(payload);
            }
            Some("timeout") => self.state = LoginState::Expired,
            Some("canceled" | "loginFailed") => self.state = LoginState::Failed { code: -1, message: None },
            _ => {}
        }
        Ok(())
    }
}

fn is_transient_disconnect(error: &OmniError) -> bool {
    match error {
        OmniError::QqSocket(_) => true,
        OmniError::Response(msg) => {
            msg.contains("connection closed") || msg.contains("connection ended") || msg.contains("send timed out")
        }
        _ => false,
    }
}

struct Connection {
    socket: Socket,
    pending: BytesMut,
}

impl Connection {
    async fn open(id: &str) -> Result<Self, OmniError> {
        let tls = tls_config()?;
        let mut path = "/ws/handshake".to_owned();
        for redirect in 0..=3 {
            let mut request = format!("wss://mu.y.qq.com{path}").into_client_request().map_err(socket_error)?;
            request.headers_mut().insert(
                "Sec-WebSocket-Protocol",
                "mqtt".parse().map_err(|_| OmniError::Response("QQ sign-in protocol is invalid".into()))?,
            );
            let mut config = WebSocketConfig::default();
            config.max_message_size = Some(MAX_PACKET as usize);
            config.max_frame_size = Some(MAX_PACKET as usize);
            let (socket, _) = tokio_tungstenite::connect_async_tls_with_config(
                request,
                Some(config),
                false,
                Some(tokio_tungstenite::Connector::Rustls(tls.clone())),
            )
            .await
            .map_err(socket_error)?;
            let mut connection = Self { socket, pending: BytesMut::new() };
            connection.send(connect_packet(id)).await?;
            let Packet::ConnAck(ack) = connection.next().await? else {
                return Err(OmniError::Response("QQ sign-in expected CONNACK".into()));
            };
            if ack.code == ConnectReturnCode::Success {
                return Ok(connection);
            }
            if redirect == 3
                || !matches!(ack.code, ConnectReturnCode::UseAnotherServer | ConnectReturnCode::ServerMoved)
            {
                return Err(OmniError::Response(format!("QQ sign-in connection rejected: {:?}", ack.code)));
            }
            let reference = ack
                .properties
                .and_then(|properties| properties.server_reference)
                .filter(|value| {
                    !value.is_empty()
                        && value.len() <= 256
                        && value.bytes().all(|b| b.is_ascii_alphanumeric() || b".:-_".contains(&b))
                })
                .ok_or_else(|| OmniError::Response("QQ sign-in redirect is invalid".into()))?;
            let (prefix, last) = path.rsplit_once('/').unwrap_or(("", &path));
            path = if last.contains(':') { format!("{prefix}/{reference}") } else { format!("{path}/{reference}") };
        }
        Err(OmniError::Response("QQ sign-in redirect limit exceeded".into()))
    }

    async fn send(&mut self, packet: Packet) -> Result<(), OmniError> {
        let mut bytes = BytesMut::new();
        packet.write(&mut bytes, Some(MAX_PACKET))?;
        tokio::time::timeout(HANDSHAKE, self.socket.send(Message::Binary(bytes.freeze())))
            .await
            .map_err(|_| OmniError::Response("QQ sign-in send timed out".into()))?
            .map_err(socket_error)
    }

    async fn next(&mut self) -> Result<Packet, OmniError> {
        loop {
            match Packet::read(&mut self.pending, Some(MAX_PACKET)) {
                Ok(packet) => return Ok(packet),
                Err(PacketError::InsufficientBytes(_)) => {}
                Err(err) => return Err(err.into()),
            }
            match self.socket.next().await.transpose().map_err(socket_error)? {
                Some(Message::Binary(data)) if self.pending.len() + data.len() <= MAX_PACKET as usize => {
                    self.pending.extend_from_slice(&data)
                }
                Some(Message::Ping(_) | Message::Pong(_)) => {}
                _ => return Err(OmniError::Response("QQ sign-in connection ended or sent invalid data".into())),
            }
        }
    }
}

fn connect_packet(id: &str) -> Packet {
    let properties = ConnectProperties {
        authentication_method: Some("pass".into()),
        user_properties: vec![
            ("tmeAppID".into(), "qqmusic".into()),
            ("business".into(), "management".into()),
            ("hashTag".into(), id.into()),
            ("clientTag".into(), "management.user".into()),
            ("userID".into(), id.into()),
        ],
        ..ConnectProperties::new()
    };
    Packet::Connect(
        Connect {
            keep_alive: 45,
            client_id: format!("{}{}", super::musicu::now_millis(), super::musicu::random_digits(4)),
            clean_start: true,
            properties: Some(properties),
        },
        None,
        None,
    )
}

fn socket_error(error: SocketError) -> OmniError {
    OmniError::QqSocket(Box::new(error))
}

fn tls_config() -> Result<std::sync::Arc<rustls::ClientConfig>, OmniError> {
    let config =
        rustls::ClientConfig::builder_with_provider(std::sync::Arc::new(rustls::crypto::ring::default_provider()))
            .with_safe_default_protocol_versions()
            .map_err(|error| socket_error(SocketError::Tls(TlsError::Rustls(Box::new(error)))))?
            .with_platform_verifier()
            .map_err(|error| socket_error(SocketError::Tls(TlsError::Rustls(Box::new(error)))))?
            .with_no_client_auth();
    Ok(std::sync::Arc::new(config))
}
