package com.brahmadeo.supertonic.tts.service;

import com.brahmadeo.supertonic.tts.service.IPlaybackListener;

interface IPlaybackService {
    oneway void synthesizeAndPlay(String text, String lang, String stylePath, float speed, int steps, int startIndex);
    oneway void addToQueue(String text, String lang, String stylePath, float speed, int steps, int startIndex);
    oneway void play();
    oneway void pause();
    oneway void stop();
    boolean isServiceActive();
    oneway void setListener(IPlaybackListener listener);
    oneway void removeListener(IPlaybackListener listener);
    oneway void exportAudio(String text, String lang, String stylePath, float speed, int steps, String outputPath);
    int getCurrentIndex();
    oneway void setSpeed(float speed);
    oneway void exportBook(String lang, String stylePath, float speed, int steps, String outputDir, int onlyChapter);
    oneway void skipTime(int direction);
    /** 2.36+: the second heard in the chapter's prepared file; -1 — read live or nothing read. */
    double getPositionSeconds();
    /** 2.37: as synthesizeAndPlay, from that very second of the prepared file (live: from the phrase). */
    oneway void synthesizeAndPlayAt(String text, String lang, String stylePath, float speed, int steps, int startIndex, double seconds);
}