package com.noticedesk.api.controller;

/** Test access to the package-private background wrapper of {@link DocumentController}. */
public final class DocumentControllerTestAccess {
    private DocumentControllerTestAccess() {}

    public static Runnable wrap(Runnable r) {
        return DocumentController.withAppClassLoader(r);
    }
}
