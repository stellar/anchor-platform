-- The last customer status delivered to each client's SEP-12 callback URL, so that the same status
-- is not delivered twice (ANCHOR-793). Rows are purged by JdbcSep12CallbackStatusStore.
CREATE TABLE sep12_callback_status (
    client_name  VARCHAR(255) NOT NULL,
    customer_id  VARCHAR(255) NOT NULL,
    status       VARCHAR(32)  NOT NULL,
    delivered_at TIMESTAMP WITHOUT TIME ZONE NOT NULL,
    PRIMARY KEY (client_name, customer_id)
);

CREATE INDEX idx_sep12_callback_status_delivered_at ON sep12_callback_status (delivered_at);
