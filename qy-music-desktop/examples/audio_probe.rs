use rodio::cpal::traits::{DeviceTrait, HostTrait};

fn main() {
    std::thread::spawn(probe).join().unwrap();
}

fn probe() {
    let host = rodio::cpal::default_host();
    println!(
        "default={:?}",
        host.default_output_device().map(|d| d.name())
    );
    match host.output_devices() {
        Ok(devices) => {
            for device in devices {
                println!(
                    "device={:?} config={:?}",
                    device.name(),
                    device.default_output_config()
                );
                println!(
                    "open={:?}",
                    rodio::OutputStream::try_from_device(&device).map(|_| "ok")
                );
            }
        }
        Err(e) => println!("enumerate={e}"),
    }
    println!(
        "default_open={:?}",
        rodio::OutputStream::try_default().map(|_| "ok")
    );
}
