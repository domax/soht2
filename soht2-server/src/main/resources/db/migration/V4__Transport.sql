ALTER TABLE soht2_history
  ADD COLUMN transport VARCHAR(16);

CREATE INDEX soht2_history_tr_idx ON soht2_history (transport);
