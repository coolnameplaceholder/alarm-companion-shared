-- Optional compact note title and preview mode. Existing bodies and revisions are untouched.
ALTER TABLE alarms ADD COLUMN note_title TEXT;
ALTER TABLE alarms ADD COLUMN notes_preview TEXT NOT NULL DEFAULT 'body' CHECK (notes_preview IN ('body','title'));
