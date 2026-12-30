//! Request bodies. Go flattens `registrationBody` into several requests; serde cannot combine `flatten` with
//! `deny_unknown_fields`, so the fields are spelled out by a macro.

use aether_core::b64::B64;
use serde::{Deserialize, Deserializer};

/// A byte field whose *presence* matters (Go: nil when absent, empty when `""` or `null`).
#[derive(Debug, Default)]
pub struct Present(pub Option<B64>);

impl<'de> Deserialize<'de> for Present {
    fn deserialize<D: Deserializer<'de>>(d: D) -> Result<Self, D::Error> {
        B64::deserialize(d).map(|b| Present(Some(b)))
    }
}

/// The registration fields shared by several bodies.
pub struct Reg<'a> {
    pub identity_key: &'a [u8],
    pub agreement_key: &'a [u8],
    pub agreement_signature: &'a [u8],
    pub auth_key: &'a [u8],
    pub registration_id: u32,
    pub encrypted_name: &'a [u8],
}

macro_rules! with_registration {
    ($(#[$m:meta])* $name:ident { $($f:ident : $t:ty),* $(,)? }) => {
        $(#[$m])*
        #[derive(serde::Deserialize, Default)]
        #[serde(deny_unknown_fields, default)]
        pub struct $name {
            $(pub $f: $t,)*
            pub identity_key: B64,
            pub identity_agreement_key: B64,
            pub identity_agreement_signature: B64,
            pub auth_key: B64,
            pub registration_id: u32,
            pub encrypted_name: B64,
        }

        impl $name {
            pub fn reg(&self) -> Reg<'_> {
                Reg {
                    identity_key: &self.identity_key,
                    agreement_key: &self.identity_agreement_key,
                    agreement_signature: &self.identity_agreement_signature,
                    auth_key: &self.auth_key,
                    registration_id: self.registration_id,
                    encrypted_name: &self.encrypted_name,
                }
            }
        }
    };
}

with_registration!(PhoneVerify { session_id: String, code: String, registration_lock: B64 });
with_registration!(PasskeyRegisterFinish {
    challenge: B64,
    credential_id: Present,
    client_data_json: B64,
    attestation_object: B64,
});
with_registration!(PasskeyLoginFinish {
    challenge: B64,
    credential_id: B64,
    client_data_json: B64,
    authenticator_data: B64,
    signature: B64,
});
with_registration!(DeviceAdd {});
with_registration!(DeviceLink { code: B64 });
with_registration!(AnonymousRegister {
    challenge: B64,
    pow_nonce: u64,
    username: Option<String>,
    delivery_key: B64,
});
with_registration!(PasscodeRegister {
    passcode: String,
    username: Option<String>,
    delivery_key: B64,
});

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct Phone {
    pub phone: String,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct PhoneChange {
    pub session_id: String,
    pub code: String,
    /// Lock token for the current number; required when the account has a registration lock.
    pub registration_lock: B64,
    /// Lock token for the new number; required with `registration_lock`.
    pub new_registration_lock: B64,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct DeviceRef {
    pub user_id: String,
    pub device_id: u8,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct TokenRequest {
    pub user_id: String,
    pub device_id: u8,
    pub nonce: B64,
    pub signature: B64,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct PushBody {
    pub kind: String,
    pub address: String,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct LockToken {
    pub token: B64,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct AddPasskeyFinish {
    pub challenge: B64,
    pub credential_id: Present,
    pub client_data_json: B64,
    pub attestation_object: B64,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct Envelope {
    pub envelope: B64,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct DeleteAccount {
    pub nonce: B64,
    pub signature: B64,
    pub registration_lock: B64,
}

#[derive(Deserialize, Default)]
#[serde(deny_unknown_fields, default)]
pub struct WebConfirm {
    pub session_id: String,
    pub code: String,
    pub registration_lock: B64,
}
