import * as mupdf from "mupdf";

export function init() {}

export function getPageCount(bytes) {
    const doc = mupdf.Document.openDocument(bytes, "application/pdf");
    try {
        return doc.countPages();
    } finally {
        doc.destroy();
    }
}

export function getPageSize(bytes, pageIndex) {
    const doc = mupdf.Document.openDocument(bytes, "application/pdf");
    try {
        const page = doc.loadPage(pageIndex);
        try {
            const [x0, y0, x1, y1] = page.getBounds();
            return new Float64Array([x1 - x0, y1 - y0]);
        } finally {
            page.destroy();
        }
    } finally {
        doc.destroy();
    }
}

export function renderPagePng(bytes, pageIndex, scale) {
    const doc = mupdf.Document.openDocument(bytes, "application/pdf");
    try {
        const page = doc.loadPage(pageIndex);
        try {
            const pixmap = page.toPixmap(
                mupdf.Matrix.scale(scale, scale),
                mupdf.ColorSpace.DeviceRGB,
                false
            );
            try {
                return pixmap.asPNG();
            } finally {
                pixmap.destroy();
            }
        } finally {
            page.destroy();
        }
    } finally {
        doc.destroy();
    }
}
