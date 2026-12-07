-- Seed AC/FAN estimated power ratings (kW) and FPL 33020 marginal electric rate (USD/kWh)
-- AC: 1.5-ton R-410A split system (~1.35 kW outdoor condenser + ~0.20 kW FMA4X1800AL 1/3 HP ECM indoor blower)
-- FAN: FMA4X1800AL 1/3 HP (1.9A FLA @ 208/230V) ECM indoor blower only
-- FPL 33020 (Hollywood, FL) 2026 RS-1 Tier 1 (<=1,000 kWh/mo) marginal all-in rate:
--   12.258c/kWh (base + fuel + storm + environmental + conservation + capacity - transition)
--   + 2.564% FL gross receipts + 5.9% Hollywood franchise fee + 10% Hollywood municipal utility tax (non-fuel) ≈ $0.1433/kWh

UPDATE main.appliance
SET consumption_kwh = 1.55
WHERE code = 'AC' AND consumption_kwh IS NULL;

UPDATE main.appliance
SET consumption_kwh = 0.20
WHERE code = 'FAN' AND consumption_kwh IS NULL;

INSERT INTO main.global_settings (key, value)
VALUES ('fpl_rate_usd_per_kwh', '0.1433')
ON CONFLICT (key) DO NOTHING;
