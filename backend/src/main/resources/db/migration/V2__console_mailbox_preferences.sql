-- Agent-managed mailboxes may predate the local mailbox inventory.
CREATE TABLE console_mailbox_preference (
    admin_id uuid NOT NULL REFERENCES admin_user(id) ON DELETE CASCADE,
    node_id uuid NOT NULL REFERENCES mail_node(id) ON DELETE CASCADE,
    address varchar(254) NOT NULL,
    group_name varchar(32) CHECK (group_name IS NULL OR char_length(group_name) BETWEEN 1 AND 32),
    starred boolean NOT NULL DEFAULT false,
    PRIMARY KEY (admin_id, node_id, address)
);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname='astrogate_app') THEN
        GRANT SELECT, INSERT, UPDATE, DELETE ON console_mailbox_preference TO astrogate_app;
    END IF;
END $$;
