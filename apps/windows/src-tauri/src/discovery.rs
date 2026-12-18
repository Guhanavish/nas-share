use mdns_sd::{ServiceDaemon, ServiceEvent, ServiceInfo};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::sync::{Arc, Mutex};

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiscoveredDevice {
    pub device_id: String,
    pub device_name: String,
    pub pubkey: String,
    pub address: String,
    pub connection_type: String,
    pub signal_strength: Option<i32>,
    /// mDNS service fullname, used to remove exactly the service that left.
    #[serde(default, skip_serializing)]
    pub service_fullname: String,
}

#[derive(Clone)]
pub struct MdnsDiscovery {
    daemon: ServiceDaemon,
    discovered: Arc<Mutex<HashMap<String, DiscoveredDevice>>>,
    own_device_id: Arc<Mutex<Option<String>>>,
}

pub fn get_primary_ipv4() -> Option<String> {
    let socket = std::net::UdpSocket::bind("0.0.0.0:0").ok()?;
    socket.connect("8.8.8.8:80").ok()?;
    let local_addr = socket.local_addr().ok()?;
    match local_addr.ip() {
        std::net::IpAddr::V4(ip) if !ip.is_link_local() && !ip.is_loopback() => {
            Some(ip.to_string())
        }
        _ => None,
    }
}

impl MdnsDiscovery {
    pub fn new() -> Result<Self, String> {
        let daemon = ServiceDaemon::new().map_err(|e| e.to_string())?;
        Ok(Self {
            daemon,
            discovered: Arc::new(Mutex::new(HashMap::new())),
            own_device_id: Arc::new(Mutex::new(None)),
        })
    }

    pub fn register_service(
        &self,
        port: u16,
        device_id: &str,
        device_name: &str,
    ) -> Result<(), String> {
        let service_type = "_nas-share._tcp.local.";
        let instance_name = format!("Nasend-{}", device_name);
        if let Ok(mut own) = self.own_device_id.lock() {
            *own = Some(device_id.to_string());
        }
        let host_name = format!("{}.local.", device_name);

        let mut properties = HashMap::new();
        properties.insert("device_id".to_string(), device_id.to_string());
        properties.insert("device_name".to_string(), device_name.to_string());
        properties.insert("version".to_string(), "0.1.0".to_string());

        let primary_ip = get_primary_ipv4().unwrap_or_default();
        crate::log_line(&format!(
            "Registering mDNS service with IP: '{}'",
            primary_ip
        ));

        let my_service = ServiceInfo::new(
            service_type,
            &instance_name,
            &host_name,
            &primary_ip,
            port,
            properties,
        )
        .map_err(|e| e.to_string())?;

        self.daemon
            .register(my_service)
            .map_err(|e| e.to_string())?;
        Ok(())
    }

    pub fn start_browsing(&self) -> Result<(), String> {
        let receiver = self
            .daemon
            .browse("_nas-share._tcp.local.")
            .map_err(|e| e.to_string())?;

        let discovered = self.discovered.clone();

        tauri::async_runtime::spawn(async move {
            while let Ok(event) = receiver.recv_async().await {
                match event {
                    ServiceEvent::ServiceResolved(info) => {
                        let props = info.get_properties();
                        let device_id = props
                            .get_property_val_str("device_id")
                            .unwrap_or(info.get_fullname())
                            .to_string();
                        let device_name = props
                            .get_property_val_str("device_name")
                            .unwrap_or(info.get_fullname())
                            .to_string();

                        let target_addr = info
                            .get_addresses()
                            .iter()
                            .find(|a| {
                                a.is_ipv4()
                                    && !a.is_loopback()
                                    && !a.to_string().starts_with("169.254")
                            })
                            .or_else(|| info.get_addresses().iter().find(|a| a.is_ipv4()));

                        if let Some(addr) = target_addr {
                            let ip_str = addr.to_string();
                            let address = format!("{}:{}", ip_str, info.get_port());

                            let device = DiscoveredDevice {
                                device_id: device_id.clone(),
                                device_name,
                                pubkey: String::new(),
                                address,
                                connection_type: "lan".to_string(),
                                signal_strength: Some(100),
                                service_fullname: info.get_fullname().to_string(),
                            };

                            if let Ok(mut map) = discovered.lock() {
                                map.insert(device_id, device);
                            }
                        }
                    }
                    ServiceEvent::ServiceRemoved(_, fullname) => {
                        // Match the exact service: a stale entry must vanish
                        // instead of being shown as online.
                        if let Ok(mut map) = discovered.lock() {
                            map.retain(|_, v| v.service_fullname != fullname);
                        }
                    }
                    _ => {}
                }
            }
        });

        Ok(())
    }

    pub fn get_discovered(&self) -> Vec<DiscoveredDevice> {
        // Never list this device as its own peer: it would try to
        // authenticate against itself and always fail with 401.
        let own = self
            .own_device_id
            .lock()
            .ok()
            .and_then(|guard| guard.clone());
        if let Ok(map) = self.discovered.lock() {
            map.values()
                .filter(|device| own.as_deref() != Some(device.device_id.as_str()))
                .cloned()
                .collect()
        } else {
            Vec::new()
        }
    }
}
