CREATE FUNCTION zh_bigram_text(input_text text) RETURNS text
LANGUAGE plpgsql IMMUTABLE PARALLEL SAFE
AS $$
DECLARE
  tokens text[] := ARRAY[]::text[];
  ascii_word text := '';
  previous_cjk text := '';
  has_bigram boolean := false;
  ch text;
  code_point integer;
BEGIN
  FOREACH ch IN ARRAY string_to_array(coalesce(input_text, ''), NULL) LOOP
    code_point := ascii(ch);
    -- Match ZhBigramTokenizer (unified ideograph and compatibility blocks).
    IF code_point BETWEEN 13312 AND 19903     -- U+3400..U+4DBF
        OR code_point BETWEEN 19968 AND 40959  -- U+4E00..U+9FFF
        OR code_point BETWEEN 63744 AND 64255  -- U+F900..U+FAFF
        OR code_point BETWEEN 131072 AND 173791 -- U+20000..U+2A6DF
        OR code_point BETWEEN 173824 AND 191471 -- U+2A700..U+2EBEF
        OR code_point BETWEEN 191472 AND 192095 -- U+2EBF0..U+2EE5F
        OR code_point BETWEEN 194560 AND 195103 -- U+2F800..U+2FA1F
        OR code_point BETWEEN 196608 AND 210047 -- U+30000..U+3347F
    THEN
      IF length(ascii_word) > 0 THEN
        tokens := array_append(tokens, ascii_word);
        ascii_word := '';
      END IF;
      IF length(previous_cjk) > 0 THEN
        tokens := array_append(tokens, previous_cjk || ch);
        has_bigram := true;
      END IF;
      previous_cjk := ch;
    ELSE
      IF length(previous_cjk) > 0 AND NOT has_bigram THEN
        tokens := array_append(tokens, previous_cjk);
      END IF;
      previous_cjk := '';
      has_bigram := false;

      IF code_point BETWEEN 65 AND 90 THEN
        ascii_word := ascii_word || chr(code_point + 32);
      ELSIF code_point BETWEEN 97 AND 122 OR code_point BETWEEN 48 AND 57 THEN
        ascii_word := ascii_word || ch;
      ELSIF length(ascii_word) > 0 THEN
        tokens := array_append(tokens, ascii_word);
        ascii_word := '';
      END IF;
    END IF;
  END LOOP;

  IF length(ascii_word) > 0 THEN
    tokens := array_append(tokens, ascii_word);
  ELSIF length(previous_cjk) > 0 AND NOT has_bigram THEN
    tokens := array_append(tokens, previous_cjk);
  END IF;
  RETURN array_to_string(tokens, ' ');
END;
$$;

ALTER TABLE vector_store
  ADD COLUMN content_tsv tsvector GENERATED ALWAYS AS
    (to_tsvector('pg_catalog.simple', zh_bigram_text(coalesce(content, '')))) STORED;

CREATE INDEX vector_store_content_tsv_idx ON vector_store USING gin (content_tsv);
