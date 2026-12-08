-- Two demo accounts so the curl example works out of the box.
INSERT INTO accounts (id, balance) VALUES ('ada', 1000000), ('bayo', 0)  -- ada: NGN 10,000
ON CONFLICT (id) DO NOTHING;
