use airsupply::crypto::{CryptoBackend, MasterPairKey, RustCrypto, SessionKey};
use airsupply::error::{Error, RpcErrorCode};
use airsupply::framing::{
    crc32, encode_frame, Framer, MAX_PAYLOAD, VCID_PLAIN_RX, VCID_PLAIN_TX, VCID_SECURE_RX,
    VCID_SECURE_TX,
};
use airsupply::protocol::{
    params_get, params_history, params_logged_data, params_start_stream, ALL_SETTING_GROUPS,
    ALL_SIGNALS, SIG_LEAK, STREAM_LEAK_2S, TIME_EPOCH,
};
use airsupply::{
    AutoSetProfilePatch, CpapProfilePatch, EprType, Event, FeatureProfilesPatch, Session,
    SessionState, SettingKey, SettingsPatch, TherapyMode, TherapyProfileName, Toggle,
};
use num_bigint::BigUint;
use serde_json::{json, Value};

const N_HEX: &str = concat!(
    "EEAF0AB9ADB38DD69C33F80AFA8FC5E86072618775FF3C0B9EA2314C9C256576",
    "D674DF7496EA81D3383B4813D692C6E0E0D5D8E250B98BE48E495C1D6089DAD15",
    "DC7D7B46154D6B6CE8EF4AD69B15D4982559B297BCF1885C529F566660E57EC68",
    "EDBC3C05726CC02FD4CBF4976EAA9AFD5138FE8376435B9FC61D2FC0EB06E3"
);

fn to_128(v: &BigUint) -> [u8; 128] {
    let raw = v.to_bytes_be();
    let mut out = [0u8; 128];
    if raw.len() >= 128 {
        out.copy_from_slice(&raw[raw.len() - 128..]);
    } else {
        out[128 - raw.len()..].copy_from_slice(&raw);
    }
    out
}

fn encrypt_device_json(sk: &SessionKey, json: &str) -> Vec<u8> {
    let crypto = RustCrypto;
    let jb = json.as_bytes();
    let padded = (2 + jb.len() + 15) & !15;
    let mut pt = vec![0u8; padded];
    pt[0..2].copy_from_slice(&(jb.len() as u16).to_le_bytes());
    pt[2..2 + jb.len()].copy_from_slice(jb);
    let iv = [0x42u8; 16];
    let ct = crypto.aes256_cbc_encrypt(sk.as_bytes(), &iv, &pt).unwrap();
    let mut payload = Vec::with_capacity(16 + ct.len());
    payload.extend_from_slice(&iv);
    payload.extend_from_slice(&ct);
    encode_frame(VCID_SECURE_RX, &payload).unwrap()
}

fn decrypt_client_frame(sk: &SessionKey, frame_bytes: &[u8]) -> (u16, Value) {
    let mut framer = Framer::new();
    let frames = framer.push(frame_bytes);
    assert_eq!(frames.len(), 1);
    let f = &frames[0];
    assert_eq!(f.vcid, VCID_SECURE_TX);
    let iv: [u8; 16] = f.payload[..16].try_into().unwrap();
    let pt = RustCrypto
        .aes256_cbc_decrypt(sk.as_bytes(), &iv, &f.payload[16..])
        .unwrap();
    let jlen = u16::from_le_bytes([pt[0], pt[1]]) as usize;
    let json_str = std::str::from_utf8(&pt[2..2 + jlen]).unwrap();
    (f.vcid, serde_json::from_str(json_str).unwrap())
}

#[test]
fn crc32_known_answer_and_framing_roundtrip() {
    assert_eq!(crc32(b"123456789"), 0xCBF4_3926);

    let msg = b"hello airmini";
    let frame = encode_frame(0x1234, msg).unwrap();

    // Feed 1 byte at a time with leading garbage and a corrupt frame in front.
    let mut stream = vec![0x00, 0xFF, 0xBE, 0xBA, 0xFE, 0xCA, 0x11, 0x22, 0x33];
    stream.extend_from_slice(&frame);

    let mut framer = Framer::new();
    let mut got = Vec::new();
    for b in &stream {
        got.extend(framer.push(&[*b]));
    }
    assert_eq!(got.len(), 1);
    assert_eq!(got[0].vcid, 0x1234);
    assert_eq!(got[0].payload, msg);

    // Oversized payload is rejected.
    let too_big = vec![0u8; MAX_PAYLOAD + 1];
    assert!(encode_frame(VCID_PLAIN_TX, &too_big).is_err());
}

#[test]
fn protocol_builders_and_vocab() {
    assert_eq!(ALL_SIGNALS.len(), 14);
    assert_eq!(
        RpcErrorCode::from_code(-11002).name(),
        "TooManySignalsRequested"
    );
    assert_eq!(SettingKey::SetPressure.as_str(), "SetPressure");
    assert_eq!(SettingKey::from_wire("FGState"), Some(SettingKey::FgState));
    assert_eq!(SettingKey::from_wire("bogus"), None);

    let logged = params_logged_data(&[SIG_LEAK], TIME_EPOCH).unwrap();
    assert_eq!(
        logged.to_string(),
        r#"[{"dataId":"TherapyOneMinutePeriodic-Leak","fromTime":"2008-01-01T00:00:00.000Z"}]"#
    );
    assert!(params_logged_data(&ALL_SIGNALS[..7], TIME_EPOCH).is_err());

    let get = params_get(ALL_SETTING_GROUPS);
    assert_eq!(
        get.to_string(),
        r#"["FGState","ActiveTherapyProfile","FeatureProfiles","TherapyProfiles"]"#
    );

    let hist = params_history(TIME_EPOCH);
    assert_eq!(
        hist.to_string(),
        r#"{"settings":{"fromDateTime":"2008-01-01T00:00:00.000Z"}}"#
    );

    let st = params_start_stream(&[STREAM_LEAK_2S], 40, 200);
    assert_eq!(
        st.to_string(),
        r#"{"dataIds":["Leak-TwoSecond"],"reportIntervalMs":200,"sampleIntervalMs":40}"#
    );
}

#[test]
fn srp6a_pairing_end_to_end_with_real_crypto() {
    let crypto = RustCrypto;
    let passkey = "1234";
    let salt = [0xAAu8; 16];
    let nonce = [0x55u8; 16];

    let mut session = Session::new();
    assert_eq!(session.state(), SessionState::Unpaired);

    session.start_pairing(passkey).unwrap();
    assert_eq!(session.state(), SessionState::Handshaking);

    // Decode client's StartKeyExchange frame.
    let tx1 = session.take_tx();
    let mut framer = Framer::new();
    let frames = framer.push(&tx1);
    assert_eq!(frames.len(), 1);
    assert_eq!(frames[0].vcid, VCID_PLAIN_TX);
    let req1: Value = serde_json::from_slice(&frames[0].payload).unwrap();
    assert_eq!(req1["method"], "StartKeyExchange");
    let a_pub_bytes = hex::decode(req1["params"]["clientPk"].as_str().unwrap()).unwrap();
    let big_a = BigUint::from_bytes_be(&a_pub_bytes);

    // Mock AirMini SRP-6a server computation.
    let n = BigUint::from_bytes_be(&hex::decode(N_HEX).unwrap());
    let g = BigUint::from(2u32);
    let n_bytes = to_128(&n);
    let mut g_pad = [0u8; 128];
    g_pad[127] = 2;

    let h_pw = crypto.sha256(passkey.as_bytes());
    let mut x_in = Vec::new();
    x_in.extend_from_slice(&salt);
    x_in.extend_from_slice(&h_pw);
    let bx = BigUint::from_bytes_be(&crypto.sha256(&x_in));
    let v = g.modpow(&bx, &n);

    let mut ng = [0u8; 256];
    ng[..128].copy_from_slice(&n_bytes);
    ng[128..].copy_from_slice(&g_pad);
    let bk = BigUint::from_bytes_be(&crypto.sha256(&ng));

    let b_sec = BigUint::from_bytes_be(&[0x33u8; 32]);
    let big_b = ((&bk * &v) + g.modpow(&b_sec, &n)) % &n;
    let b_bytes = to_128(&big_b);

    // Interleave a HeartBeat before the actual reply — must be ignored.
    let hb = encode_frame(VCID_PLAIN_RX, br#"{"method":"HeartBeat"}"#).unwrap();
    assert!(session.feed(&hb).unwrap().is_empty());

    let reply1 = json!({
        "id": 1,
        "result": {
            "serverPk": hex::encode_upper(b_bytes),
            "salt": hex::encode_upper(salt),
        }
    });
    let f1 = encode_frame(VCID_PLAIN_RX, reply1.to_string().as_bytes()).unwrap();
    assert!(session.feed(&f1).unwrap().is_empty());

    // Client should have sent ConfirmKeyExchange with M1.
    let tx2 = session.take_tx();
    let frames2 = framer.push(&tx2);
    assert_eq!(frames2.len(), 1);
    let req2: Value = serde_json::from_slice(&frames2[0].payload).unwrap();
    assert_eq!(req2["method"], "ConfirmKeyExchange");
    let client_m1 = hex::decode(req2["params"]["clientConfirmation"].as_str().unwrap()).unwrap();

    // Server computes S, K, M1, M2 and verifies client M1.
    let mut ab = [0u8; 256];
    ab[..128].copy_from_slice(&a_pub_bytes);
    ab[128..].copy_from_slice(&b_bytes);
    let bu = BigUint::from_bytes_be(&crypto.sha256(&ab));

    let s = ((&big_a * v.modpow(&bu, &n)) % &n).modpow(&b_sec, &n);
    let k_server = crypto.sha256(&to_128(&s));

    let h_n = crypto.sha256(&n_bytes);
    let h_g = crypto.sha256(&g_pad);
    let mut xored = [0u8; 32];
    for i in 0..32 {
        xored[i] = h_n[i] ^ h_g[i];
    }
    let mut m1_in = Vec::new();
    m1_in.extend_from_slice(&xored);
    m1_in.extend_from_slice(&salt);
    m1_in.extend_from_slice(&a_pub_bytes);
    m1_in.extend_from_slice(&b_bytes);
    m1_in.extend_from_slice(&k_server);
    let expected_m1 = crypto.sha256(&m1_in);
    assert_eq!(client_m1, expected_m1);

    let mut m2_in = Vec::new();
    m2_in.extend_from_slice(&a_pub_bytes);
    m2_in.extend_from_slice(&expected_m1);
    m2_in.extend_from_slice(&k_server);
    let m2 = crypto.sha256(&m2_in);

    let reply2 = json!({
        "id": 2,
        "result": {
            "serverConfirmation": hex::encode_upper(m2),
            "nonce": hex::encode_upper(nonce),
        }
    });
    let f2 = encode_frame(VCID_PLAIN_RX, reply2.to_string().as_bytes()).unwrap();
    let events = session.feed(&f2).unwrap();
    assert_eq!(events.len(), 1);
    match &events[0] {
        Event::Paired {
            master_pair_key,
            session_key,
        } => {
            assert_eq!(master_pair_key.as_bytes(), &k_server);
            let mut sk_in = Vec::new();
            sk_in.extend_from_slice(&k_server);
            sk_in.extend_from_slice(&nonce);
            assert_eq!(session_key.as_bytes(), &crypto.sha256(&sk_in));
        }
        other => panic!("expected Event::Paired, got {other:?}"),
    }
    assert_eq!(session.state(), SessionState::SessionOpen);
}

#[test]
fn reconnect_read_and_write_roundtrip_with_real_aes() {
    let crypto = RustCrypto;
    let mpk = MasterPairKey::from_hex(
        "00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF",
    )
    .unwrap();

    let mut session = Session::new();
    // Calls before session is open fail with InvalidState.
    assert!(matches!(
        session.get_version(),
        Err(Error::InvalidState { .. })
    ));

    session.start_reconnect(&mpk).unwrap();
    let tx = session.take_tx();
    let mut framer = Framer::new();
    let req: Value = serde_json::from_slice(&framer.push(&tx)[0].payload).unwrap();
    assert_eq!(req["method"], "RequestSession");

    let chal = [0xAA, 0xBB, 0xCC, 0xDD];
    let nonce = [0x11, 0x22, 0x33, 0x44];
    let f_chal = encode_frame(
        VCID_PLAIN_RX,
        br#"{"challenge":"AABBCCDD","nonce":"11223344"}"#,
    )
    .unwrap();
    assert!(session.feed(&f_chal).unwrap().is_empty());

    let tx = session.take_tx();
    let check_req: Value = serde_json::from_slice(&framer.push(&tx)[0].payload).unwrap();
    assert_eq!(check_req["method"], "CheckSessionIntegrity");
    let expected_hmac = hex::encode_upper(crypto.hmac_sha256(mpk.as_bytes(), &chal));
    assert_eq!(check_req["params"]["response"], expected_hmac);

    let f_conf = encode_frame(VCID_PLAIN_RX, br#"{"confirmation":true}"#).unwrap();
    let evs = session.feed(&f_conf).unwrap();
    let sk = match &evs[0] {
        Event::SessionOpened { session_key } => session_key.clone(),
        other => panic!("expected SessionOpened, got {other:?}"),
    };
    let mut sk_in = Vec::new();
    sk_in.extend_from_slice(mpk.as_bytes());
    sk_in.extend_from_slice(&nonce);
    assert_eq!(sk.as_bytes(), &crypto.sha256(&sk_in));

    // Read: GetVersion
    let id_ver = session.get_version().unwrap();
    let (_, req_json) = decrypt_client_frame(&sk, &session.take_tx());
    assert_eq!(req_json["method"], "GetVersion");
    assert_eq!(req_json["id"], id_ver.0);

    let resp = json!({ "id": id_ver.0, "result": { "fw": "SW03900" } }).to_string();
    let evs = session.feed(&encrypt_device_json(&sk, &resp)).unwrap();
    match &evs[0] {
        Event::Response { id, result } => {
            assert_eq!(*id, id_ver);
            assert_eq!(result.as_ref().unwrap()["fw"], "SW03900");
        }
        other => panic!("unexpected {other:?}"),
    }

    // Write: validated SettingsPatch
    let patch = SettingsPatch {
        active_therapy_profile: Some(TherapyProfileName::AutoSetProfile),
        autoset_profile: Some(AutoSetProfilePatch {
            therapy_mode: Some(TherapyMode::AutoSet),
            min_pressure: Some(6.0),
            max_pressure: Some(14.0),
            start_pressure: Some(5.0),
        }),
        feature_profiles: Some(FeatureProfilesPatch {
            epr_enable: Some(Toggle::On),
            epr_type: Some(EprType::FullTime),
            epr_pressure: Some(2),
            smart_start: Some(Toggle::On),
            ..Default::default()
        }),
        ..Default::default()
    };
    let id_set = session.set_patch(&patch).unwrap();
    let (_, set_json) = decrypt_client_frame(&sk, &session.take_tx());
    assert_eq!(set_json["method"], "Set");
    assert_eq!(set_json["params"]["ActiveTherapyProfile"], "AutoSetProfile");
    assert_eq!(
        set_json["params"]["TherapyProfiles"]["AutoSetProfile"]["MinPressure"],
        6.0
    );
    assert_eq!(
        set_json["params"]["FeatureProfiles"]["EprFeature"]["EprPressure"],
        2
    );

    let set_resp = json!({ "id": id_set.0, "result": {} }).to_string();
    let evs = session.feed(&encrypt_device_json(&sk, &set_resp)).unwrap();
    assert!(matches!(evs[0], Event::Response { id, result: Ok(_) } if id == id_set));

    // Write: flat setting + control command
    let id_flat = session.set_setting("SmartStop", "On").unwrap();
    let (_, flat_json) = decrypt_client_frame(&sk, &session.take_tx());
    assert_eq!(flat_json["method"], "Set");
    assert_eq!(flat_json["params"]["setting"], "SmartStop");
    assert_eq!(flat_json["params"]["value"], "On");
    assert_ne!(id_flat, id_set);

    let id_ctrl = session.enter_standby().unwrap();
    let (_, ctrl_json) = decrypt_client_frame(&sk, &session.take_tx());
    assert_eq!(ctrl_json["method"], "EnterStandby");
    assert_eq!(ctrl_json["id"], id_ctrl.0);

    // Notification filtering: LoggedData delivered, HeartBeat dropped.
    let notif = encrypt_device_json(&sk, r#"{"method":"LoggedData","params":{"logStreamId":2}}"#);
    let evs = session.feed(&notif).unwrap();
    assert!(matches!(&evs[0], Event::Notification { method, .. } if method == "LoggedData"));

    let hb = encrypt_device_json(&sk, r#"{"method":"HeartBeat"}"#);
    assert!(session.feed(&hb).unwrap().is_empty());

    // Device error response
    let id_err = session.get(&["Bogus"]).unwrap();
    let _ = session.take_tx();
    let err_resp =
        json!({ "id": id_err.0, "error": { "code": -32602, "message": "Invalid params" } })
            .to_string();
    let evs = session.feed(&encrypt_device_json(&sk, &err_resp)).unwrap();
    match &evs[0] {
        Event::Response {
            id,
            result: Err(Error::Device(e)),
        } => {
            assert_eq!(*id, id_err);
            assert_eq!(e.kind(), RpcErrorCode::InvalidParams);
        }
        other => panic!("expected device error, got {other:?}"),
    }
}

#[test]
fn settings_patch_validates_clinical_bounds() {
    // Out-of-range pressure
    let bad_p = SettingsPatch {
        cpap_profile: Some(CpapProfilePatch {
            set_pressure: Some(25.0),
            ..Default::default()
        }),
        ..Default::default()
    };
    assert!(bad_p.to_params().is_err());

    // min > max
    let inverted = SettingsPatch {
        autoset_profile: Some(AutoSetProfilePatch {
            min_pressure: Some(15.0),
            max_pressure: Some(10.0),
            ..Default::default()
        }),
        ..Default::default()
    };
    assert!(inverted.to_params().is_err());

    // EPR out of range
    let bad_epr = SettingsPatch {
        feature_profiles: Some(FeatureProfilesPatch {
            epr_pressure: Some(4),
            ..Default::default()
        }),
        ..Default::default()
    };
    assert!(bad_epr.to_params().is_err());

    // Empty patch rejected
    assert!(SettingsPatch::default().to_params().is_err());
}

#[cfg(feature = "tokio")]
#[tokio::test]
async fn async_client_over_duplex() {
    use airsupply::AsyncClient;
    use tokio::io::{AsyncReadExt, AsyncWriteExt};

    let (client_io, mut device_io) = tokio::io::duplex(8192);
    let mpk = MasterPairKey::from_hex(
        "00112233445566778899AABBCCDDEEFF00112233445566778899AABBCCDDEEFF",
    )
    .unwrap();
    let mpk_dev = mpk.clone();

    let server = tokio::spawn(async move {
        let crypto = RustCrypto;
        let mut framer = Framer::new();
        let mut buf = [0u8; 4096];

        // 1. Read RequestSession, reply with challenge+nonce
        let n = device_io.read(&mut buf).await.unwrap();
        let frames = framer.push(&buf[..n]);
        assert_eq!(frames.len(), 1);
        let f_chal = encode_frame(
            VCID_PLAIN_RX,
            br#"{"challenge":"AABBCCDD","nonce":"11223344"}"#,
        )
        .unwrap();
        device_io.write_all(&f_chal).await.unwrap();

        // 2. Read CheckSessionIntegrity, reply confirmation
        let n = device_io.read(&mut buf).await.unwrap();
        let frames = framer.push(&buf[..n]);
        assert_eq!(frames.len(), 1);
        let f_conf = encode_frame(VCID_PLAIN_RX, br#"{"confirmation":true}"#).unwrap();
        device_io.write_all(&f_conf).await.unwrap();

        let mut sk_in = Vec::new();
        sk_in.extend_from_slice(mpk_dev.as_bytes());
        sk_in.extend_from_slice(&[0x11, 0x22, 0x33, 0x44]);
        let sk = SessionKey::from_bytes(crypto.sha256(&sk_in));

        // 3. Read GetVersion, reply encrypted
        let n = device_io.read(&mut buf).await.unwrap();
        let (_, req) = decrypt_client_frame(&sk, &buf[..n]);
        assert_eq!(req["method"], "GetVersion");
        let id = req["id"].as_u64().unwrap();
        let resp = json!({ "id": id, "result": { "rpc": "2.0" } }).to_string();
        device_io
            .write_all(&encrypt_device_json(&sk, &resp))
            .await
            .unwrap();
    });

    let mut client = AsyncClient::new(client_io);
    client.open_session(&mpk).await.unwrap();
    let ver = client.get_version().await.unwrap();
    assert_eq!(ver["rpc"], "2.0");
    server.await.unwrap();
}
