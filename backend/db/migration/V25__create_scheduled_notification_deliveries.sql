-- Owner approved V25 for #121; future shopping reservations shift to V26+.
-- Store only internal identifiers, not message text / endpoint / credentials.
CREATE TABLE scheduled_notification_deliveries (
    tenant_id UUID NOT NULL REFERENCES tenants(id) ON DELETE CASCADE,
    job TEXT NOT NULL CHECK (job IN ('daily-incomplete','tomorrow','reminder')),
    recipient_member_id UUID NOT NULL,
    subscription_id UUID NOT NULL,
    channel TEXT NOT NULL CHECK (channel = 'webpush'),
    delivery_key TEXT NOT NULL CHECK (length(delivery_key) BETWEEN 1 AND 100),
    state TEXT NOT NULL CHECK (state IN ('IN_FLIGHT','SENT','TERMINAL')),
    lease_token UUID,
    lease_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    sent_at TIMESTAMPTZ,
    PRIMARY KEY (tenant_id, job, recipient_member_id, subscription_id, channel, delivery_key),
    CHECK ((state = 'IN_FLIGHT' AND lease_token IS NOT NULL AND lease_until IS NOT NULL AND sent_at IS NULL)
        OR (state IN ('SENT','TERMINAL') AND lease_token IS NULL AND lease_until IS NULL AND sent_at IS NOT NULL))
);
CREATE INDEX idx_scheduled_notification_deliveries_retention
    ON scheduled_notification_deliveries (tenant_id, created_at);
ALTER TABLE scheduled_notification_deliveries ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_isolation_policy ON scheduled_notification_deliveries
    USING (tenant_id = current_setting('app.current_tenant_id')::uuid)
    WITH CHECK (tenant_id = current_setting('app.current_tenant_id')::uuid);
GRANT SELECT, INSERT, UPDATE, DELETE ON scheduled_notification_deliveries TO housework_app;
REVOKE ALL ON scheduled_notification_deliveries FROM PUBLIC;
