//! AirMini JSON-RPC 2.0 protocol vocabulary, typed settings, and parameter builders.

use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};

use crate::error::{Error, Result};

// ---- JSON-RPC method names ------------------------------------------------

pub const METHOD_GET_VERSION: &str = "GetVersion";
pub const METHOD_GET_DATETIME: &str = "GetDateTime";
pub const METHOD_GET: &str = "Get";
pub const METHOD_SET: &str = "Set";
pub const METHOD_GET_LOGGED_DATA: &str = "GetLoggedData";
pub const METHOD_GET_HISTORY: &str = "GetHistory";
pub const METHOD_START_STREAM: &str = "StartStream";
pub const METHOD_SUBSCRIBE_EVENT: &str = "SubscribeEvent";
pub const METHOD_ENTER_THERAPY: &str = "EnterTherapy";
pub const METHOD_ENTER_MASK_FIT: &str = "EnterMaskFit";
pub const METHOD_ENTER_STANDBY: &str = "EnterStandby";
pub const METHOD_ERASE_DATA: &str = "EraseData";
pub const METHOD_GENERATE_AUTH_CODE: &str = "GenerateAuthCode";
pub const METHOD_DISCARD_PAIR_KEY: &str = "DiscardPairKey";
pub const METHOD_BT_DISCONNECT: &str = "BtDisconnect";

// Handshake methods (plaintext channel)
pub const METHOD_START_KEY_EXCHANGE: &str = "StartKeyExchange";
pub const METHOD_CONFIRM_KEY_EXCHANGE: &str = "ConfirmKeyExchange";
pub const METHOD_REQUEST_SESSION: &str = "RequestSession";
pub const METHOD_CHECK_SESSION_INTEGRITY: &str = "CheckSessionIntegrity";

// ---- Notification method names --------------------------------------------

pub const NOTIFY_LOGGED_DATA: &str = "LoggedData";
pub const NOTIFY_STREAM_DATA: &str = "StreamData";
pub const NOTIFY_HEARTBEAT: &str = "HeartBeat";

// ---- GetLoggedData signal IDs ---------------------------------------------

pub const SIG_LEAK: &str = "TherapyOneMinutePeriodic-Leak";
pub const SIG_INSP_PRESSURE: &str = "TherapyOneMinutePeriodic-InspiratoryPressure";
pub const SIG_BLOWER_FLOW: &str = "Diagnostic25HzPeriodic-BlowerFlow";
pub const SIG_BLOWER_PRESSURE: &str = "Diagnostic25HzPeriodic-BlowerPressure";
pub const SIG_THERAPY_STATUS: &str = "UsageEvents-TherapyStatusEvent";
pub const SIG_RESPIRATORY_EVENT: &str = "TherapyEvents-RespiratoryEvent";
pub const SIG_ACTIVITY_FREQUENT: &str = "SystemActivityEvents-FrequentActivityEvent";
pub const SIG_ACTIVITY_SPORADIC: &str = "SystemActivityEvents-SporadicActivityEvent";
pub const SIG_ERR_RECOVERABLE: &str = "SystemExceptionEvents-RecoverableError";
pub const SIG_ERR_SYSTEM: &str = "SystemExceptionEvents-SystemError";
pub const SIG_ERR_APP: &str = "DiagnosticExceptionEvents-AppError";
pub const SIG_ERR_LOG_INFO: &str = "DiagnosticExceptionEvents-ErrorLogInfo";
pub const SIG_ERR_FATAL: &str = "DiagnosticExceptionEvents-FatalError";
pub const SIG_ERR_RESETTABLE: &str = "DiagnosticExceptionEvents-ResettableError";

/// All 14 known `GetLoggedData` signal identifiers.
pub const ALL_SIGNALS: &[&str] = &[
    SIG_LEAK,
    SIG_INSP_PRESSURE,
    SIG_BLOWER_FLOW,
    SIG_BLOWER_PRESSURE,
    SIG_THERAPY_STATUS,
    SIG_RESPIRATORY_EVENT,
    SIG_ACTIVITY_FREQUENT,
    SIG_ACTIVITY_SPORADIC,
    SIG_ERR_RECOVERABLE,
    SIG_ERR_SYSTEM,
    SIG_ERR_APP,
    SIG_ERR_LOG_INFO,
    SIG_ERR_FATAL,
    SIG_ERR_RESETTABLE,
];

/// Maximum number of signals accepted by the firmware in a single `GetLoggedData` request.
pub const MAX_SIGNALS_PER_REQUEST: usize = 6;

/// Earliest `fromTime`/`fromDateTime` floor accepted by the device for fetching full history.
pub const TIME_EPOCH: &str = "2008-01-01T00:00:00.000Z";

// ---- Get setting-group names ----------------------------------------------

pub const GROUP_MACHINE_METRICS: &str = "MachineMetrics";
pub const GROUP_FG_STATE: &str = "FGState";
pub const GROUP_ACTIVE_PROFILE: &str = "ActiveTherapyProfile";
pub const GROUP_FEATURE_PROFILES: &str = "FeatureProfiles";
pub const GROUP_THERAPY_PROFILES: &str = "TherapyProfiles";

/// The four setting/state groups fetched together by [`crate::Session::get_settings`].
pub const ALL_SETTING_GROUPS: &[&str] = &[
    GROUP_FG_STATE,
    GROUP_ACTIVE_PROFILE,
    GROUP_FEATURE_PROFILES,
    GROUP_THERAPY_PROFILES,
];

// ---- StartStream signal types ---------------------------------------------

pub const STREAM_PRESSURE_50HZ: &str = "InspiratoryPressure-50hz";
pub const STREAM_MASK_PRESSURE_100HZ: &str = "MaskPressure-100hz";
pub const STREAM_LEAK_2S: &str = "Leak-TwoSecond";
pub const STREAM_REMAINING_RAMP: &str = "RemainingRampTime";

// ---- Respiratory event types ----------------------------------------------

pub const EVENT_HYPOPNEA: &str = "Hypopnea";
pub const EVENT_OBSTRUCTIVE_APNEA: &str = "ObstructiveApnea";
pub const EVENT_CENTRAL_APNEA: &str = "CentralApnea";
pub const EVENT_APNEA: &str = "Apnea";
pub const EVENT_RERA: &str = "Rera";

// ---- Typed setting keys & values ------------------------------------------

/// Known AirMini therapy and feature setting field names.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum SettingKey {
    TherapyMode,
    SetPressure,
    StartPressure,
    MinPressure,
    MaxPressure,
    RampEnable,
    RampTime,
    EprEnable,
    EprType,
    EprPressure,
    SmartStart,
    SmartStop,
    AutoSetComfort,
    MaskType,
    FgState,
}

impl SettingKey {
    /// Exact on-wire field name.
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::TherapyMode => "TherapyMode",
            Self::SetPressure => "SetPressure",
            Self::StartPressure => "StartPressure",
            Self::MinPressure => "MinPressure",
            Self::MaxPressure => "MaxPressure",
            Self::RampEnable => "RampEnable",
            Self::RampTime => "RampTime",
            Self::EprEnable => "EprEnable",
            Self::EprType => "EprType",
            Self::EprPressure => "EprPressure",
            Self::SmartStart => "SmartStart",
            Self::SmartStop => "SmartStop",
            Self::AutoSetComfort => "AutoSetComfort",
            Self::MaskType => "MaskType",
            Self::FgState => "FGState",
        }
    }

    /// Reverse lookup from an on-wire field name.
    pub fn from_wire(key: &str) -> Option<Self> {
        match key {
            "TherapyMode" => Some(Self::TherapyMode),
            "SetPressure" => Some(Self::SetPressure),
            "StartPressure" => Some(Self::StartPressure),
            "MinPressure" => Some(Self::MinPressure),
            "MaxPressure" => Some(Self::MaxPressure),
            "RampEnable" => Some(Self::RampEnable),
            "RampTime" => Some(Self::RampTime),
            "EprEnable" => Some(Self::EprEnable),
            "EprType" => Some(Self::EprType),
            "EprPressure" => Some(Self::EprPressure),
            "SmartStart" => Some(Self::SmartStart),
            "SmartStop" => Some(Self::SmartStop),
            "AutoSetComfort" => Some(Self::AutoSetComfort),
            "MaskType" => Some(Self::MaskType),
            "FGState" => Some(Self::FgState),
            _ => None,
        }
    }
}

/// On/Off/Auto string switch used by AirMini firmware settings.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum Toggle {
    On,
    Off,
    Auto,
}

impl Toggle {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::On => "On",
            Self::Off => "Off",
            Self::Auto => "Auto",
        }
    }
}

/// Therapy mode wire values.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum TherapyMode {
    #[serde(rename = "CPAP")]
    Cpap,
    AutoSet,
    HerAuto,
}

impl TherapyMode {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Cpap => "CPAP",
            Self::AutoSet => "AutoSet",
            Self::HerAuto => "HerAuto",
        }
    }
}

/// Therapy profile container names under `TherapyProfiles` and `ActiveTherapyProfile`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum TherapyProfileName {
    CpapProfile,
    AutoSetProfile,
    AutoSetForHerProfile,
}

impl TherapyProfileName {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::CpapProfile => "CpapProfile",
            Self::AutoSetProfile => "AutoSetProfile",
            Self::AutoSetForHerProfile => "AutoSetForHerProfile",
        }
    }
}

/// EPR (Expiratory Pressure Relief) mode.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub enum EprType {
    Ramp,
    FullTime,
}

impl EprType {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Ramp => "Ramp",
            Self::FullTime => "FullTime",
        }
    }
}

/// Validate a CPAP/AutoSet therapy pressure in cmH2O (AirMini clinical range: 4.0..=20.0).
pub fn validate_pressure(cm_h2o: f64) -> Result<f64> {
    if !cm_h2o.is_finite() || !(4.0..=20.0).contains(&cm_h2o) {
        return Err(Error::InvalidArgument(format!(
            "pressure {cm_h2o} cmH2O out of valid range 4.0..=20.0"
        )));
    }
    Ok(cm_h2o)
}

/// Validate an EPR pressure relief level in cmH2O (1..=3).
pub fn validate_epr_pressure(level: u8) -> Result<u8> {
    if !(1..=3).contains(&level) {
        return Err(Error::InvalidArgument(format!(
            "EPR pressure {level} out of valid range 1..=3"
        )));
    }
    Ok(level)
}

/// Validate a ramp duration in minutes (0..=45).
pub fn validate_ramp_time(minutes: u8) -> Result<u8> {
    if minutes > 45 {
        return Err(Error::InvalidArgument(format!(
            "ramp time {minutes} min out of valid range 0..=45"
        )));
    }
    Ok(minutes)
}

/// Nested `Set` payload matching the `Get` response schema (`ActiveTherapyProfile`,
/// `FeatureProfiles`, `TherapyProfiles`).
///
/// Only populated fields are serialized, so callers can send minimal, targeted patches.
#[derive(Debug, Default, Clone, PartialEq)]
pub struct SettingsPatch {
    pub active_therapy_profile: Option<TherapyProfileName>,
    pub cpap_profile: Option<CpapProfilePatch>,
    pub autoset_profile: Option<AutoSetProfilePatch>,
    pub autoset_for_her_profile: Option<AutoSetProfilePatch>,
    pub feature_profiles: Option<FeatureProfilesPatch>,
}

/// Patch for `TherapyProfiles.CpapProfile`.
#[derive(Debug, Default, Clone, PartialEq)]
pub struct CpapProfilePatch {
    pub therapy_mode: Option<TherapyMode>,
    pub set_pressure: Option<f64>,
    pub start_pressure: Option<f64>,
}

/// Patch for `TherapyProfiles.AutoSetProfile` or `AutoSetForHerProfile`.
#[derive(Debug, Default, Clone, PartialEq)]
pub struct AutoSetProfilePatch {
    pub therapy_mode: Option<TherapyMode>,
    pub min_pressure: Option<f64>,
    pub max_pressure: Option<f64>,
    pub start_pressure: Option<f64>,
}

/// Patch for `FeatureProfiles`.
#[derive(Debug, Default, Clone, PartialEq)]
pub struct FeatureProfilesPatch {
    pub ramp_enable: Option<Toggle>,
    pub ramp_time: Option<u8>,
    pub epr_enable: Option<Toggle>,
    pub epr_type: Option<EprType>,
    pub epr_pressure: Option<u8>,
    pub smart_start: Option<Toggle>,
    pub smart_stop: Option<Toggle>,
    pub autoset_comfort: Option<Toggle>,
    pub mask_type: Option<String>,
}

impl SettingsPatch {
    /// Validate clinical bounds on all populated fields and serialize to a JSON
    /// object suitable for the `Set` RPC method.
    pub fn to_params(&self) -> Result<Value> {
        let mut root = Map::new();

        if let Some(active) = self.active_therapy_profile {
            root.insert(
                GROUP_ACTIVE_PROFILE.into(),
                Value::String(active.as_str().into()),
            );
        }

        let mut therapy_profiles = Map::new();
        if let Some(cpap) = &self.cpap_profile {
            let mut m = Map::new();
            if let Some(mode) = cpap.therapy_mode {
                m.insert("TherapyMode".into(), Value::String(mode.as_str().into()));
            }
            if let Some(p) = cpap.set_pressure {
                validate_pressure(p)?;
                m.insert("SetPressure".into(), json!(p));
            }
            if let Some(p) = cpap.start_pressure {
                validate_pressure(p)?;
                m.insert("StartPressure".into(), json!(p));
            }
            if !m.is_empty() {
                therapy_profiles.insert("CpapProfile".into(), Value::Object(m));
            }
        }

        for (name, opt) in [
            ("AutoSetProfile", &self.autoset_profile),
            ("AutoSetForHerProfile", &self.autoset_for_her_profile),
        ] {
            if let Some(auto) = opt {
                let mut m = Map::new();
                if let Some(mode) = auto.therapy_mode {
                    m.insert("TherapyMode".into(), Value::String(mode.as_str().into()));
                }
                if let Some(p) = auto.min_pressure {
                    validate_pressure(p)?;
                    m.insert("MinPressure".into(), json!(p));
                }
                if let Some(p) = auto.max_pressure {
                    validate_pressure(p)?;
                    m.insert("MaxPressure".into(), json!(p));
                }
                if let (Some(min_p), Some(max_p)) = (auto.min_pressure, auto.max_pressure) {
                    if min_p > max_p {
                        return Err(Error::InvalidArgument(format!(
                            "min_pressure ({min_p}) exceeds max_pressure ({max_p})"
                        )));
                    }
                }
                if let Some(p) = auto.start_pressure {
                    validate_pressure(p)?;
                    m.insert("StartPressure".into(), json!(p));
                }
                if !m.is_empty() {
                    therapy_profiles.insert(name.into(), Value::Object(m));
                }
            }
        }

        if !therapy_profiles.is_empty() {
            root.insert(
                GROUP_THERAPY_PROFILES.into(),
                Value::Object(therapy_profiles),
            );
        }

        if let Some(fp) = &self.feature_profiles {
            let mut features = Map::new();

            let mut ramp = Map::new();
            if let Some(en) = fp.ramp_enable {
                ramp.insert("RampEnable".into(), Value::String(en.as_str().into()));
            }
            if let Some(t) = fp.ramp_time {
                validate_ramp_time(t)?;
                ramp.insert("RampTime".into(), json!(t));
            }
            if !ramp.is_empty() {
                features.insert("RampFeature".into(), Value::Object(ramp));
            }

            let mut epr = Map::new();
            if let Some(en) = fp.epr_enable {
                epr.insert("EprEnable".into(), Value::String(en.as_str().into()));
            }
            if let Some(ty) = fp.epr_type {
                epr.insert("EprType".into(), Value::String(ty.as_str().into()));
            }
            if let Some(lvl) = fp.epr_pressure {
                validate_epr_pressure(lvl)?;
                epr.insert("EprPressure".into(), json!(lvl));
            }
            if !epr.is_empty() {
                features.insert("EprFeature".into(), Value::Object(epr));
            }

            let mut smart = Map::new();
            if let Some(en) = fp.smart_start {
                smart.insert("SmartStart".into(), Value::String(en.as_str().into()));
            }
            if let Some(en) = fp.smart_stop {
                smart.insert("SmartStop".into(), Value::String(en.as_str().into()));
            }
            if !smart.is_empty() {
                features.insert("SmartStartFeature".into(), Value::Object(smart));
            }

            if let Some(comfort) = fp.autoset_comfort {
                let mut c = Map::new();
                c.insert("AutoSetComfort".into(), Value::String(comfort.as_str().into()));
                features.insert("AutoSetComfortFeature".into(), Value::Object(c));
            }

            if let Some(mask) = &fp.mask_type {
                features.insert("MaskType".into(), Value::String(mask.clone()));
            }

            if !features.is_empty() {
                root.insert(GROUP_FEATURE_PROFILES.into(), Value::Object(features));
            }
        }

        if root.is_empty() {
            return Err(Error::InvalidArgument(
                "SettingsPatch has no fields populated".into(),
            ));
        }

        Ok(Value::Object(root))
    }
}

// ---- JSON-RPC params builders ---------------------------------------------

/// Build params for `Get`: `["key0", "key1", ...]`.
pub fn params_get(keys: &[&str]) -> Value {
    Value::Array(keys.iter().map(|k| Value::String((*k).into())).collect())
}

/// Build params for `GetLoggedData`: `[{"dataId": sig, "fromTime": from_iso}, ...]`.
pub fn params_logged_data(signals: &[&str], from_iso: &str) -> Result<Value> {
    if signals.len() > MAX_SIGNALS_PER_REQUEST {
        return Err(Error::InvalidArgument(format!(
            "requested {} signals, device cap is {}",
            signals.len(),
            MAX_SIGNALS_PER_REQUEST
        )));
    }
    let arr = signals
        .iter()
        .map(|s| json!({ "dataId": s, "fromTime": from_iso }))
        .collect();
    Ok(Value::Array(arr))
}

/// Build params for `GetHistory`: `{"settings": {"fromDateTime": from_iso}}`.
pub fn params_history(from_iso: &str) -> Value {
    json!({ "settings": { "fromDateTime": from_iso } })
}

/// Build params for `StartStream`:
/// `{"dataIds": [...], "sampleIntervalMs": s, "reportIntervalMs": r}`.
pub fn params_start_stream(
    stream_types: &[&str],
    sample_interval_ms: u32,
    report_interval_ms: u32,
) -> Value {
    json!({
        "dataIds": stream_types,
        "sampleIntervalMs": sample_interval_ms,
        "reportIntervalMs": report_interval_ms,
    })
}

/// Build flat `Set` params: `{"setting": key, "value": value}`.
pub fn params_set_setting(key: &str, value: Value) -> Value {
    json!({ "setting": key, "value": value })
}
