#![allow(dead_code)]

#[path = "../../../../android-native/native-bridge/src/netease/api.rs"]
pub mod api;
#[path = "../../../../android-native/native-bridge/src/netease/client.rs"]
pub mod client;
#[path = "../../../../android-native/native-bridge/src/netease/crypto.rs"]
pub mod crypto;
#[path = "../../../../android-native/native-bridge/src/netease/models.rs"]
pub mod models;

pub use client::NeteaseClient;
