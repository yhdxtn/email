-- New app consent is isolated from directory credentials and from other administrators.
CREATE TABLE microsoft_application (
    singleton boolean PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    client_id uuid NOT NULL,
    secret_cipher text NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);
CREATE TABLE microsoft_link (
    admin_id uuid NOT NULL REFERENCES admin_user(id) ON DELETE CASCADE,
    directory_id bigint NOT NULL CHECK (directory_id>0),
    client_id uuid NOT NULL,
    account_key text NOT NULL,
    grant_id uuid NOT NULL UNIQUE,
    graph_user_key text NOT NULL,
    refresh_cipher text,
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (admin_id,directory_id,client_id)
);
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='astrogate_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON microsoft_application, microsoft_link TO astrogate_app;
    END IF;
END $$;
