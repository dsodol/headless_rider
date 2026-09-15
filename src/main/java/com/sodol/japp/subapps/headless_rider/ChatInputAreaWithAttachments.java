package com.sodol.japp.subapps.headless_rider;

import com.sodol.japp.core.App;
import com.sodol.japp.shared.ChatInputArea;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.layout.RowLayout;
import org.eclipse.swt.widgets.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public class ChatInputAreaWithAttachments extends ChatInputArea {
    private static final Logger log = LoggerFactory.getLogger(MethodHandles.lookup().lookupClass());

    private final List<Path> attachedFiles = new ArrayList<>();
    private Composite attachmentStrip;
    private Image attachIcon;

    public ChatInputAreaWithAttachments(Composite parent, int style, App app) {
        super(parent, style, app);
    }

    @Override
    protected void createContent() {
        super.createContent();

        // Add attachment button to button grid
        Path iconPath = app.getWorkingDirectory().resolve("data/google_icons/01_file_operations/attachment.png");
        attachIcon = loadIcon(iconPath, false);

        Button attachButton = new Button(buttonCol, SWT.PUSH | SWT.FLAT);
        attachButton.setImage(attachIcon);
        attachButton.setToolTipText("Add file");
        attachButton.addListener(SWT.Selection, e -> onAddFile());

        // Move attachment button to be first (before other buttons) by moving it above send
        // Actually just leave it at the end — the grid handles layout

        // Attachment strip — below text input, above everything else
        // Re-layout: we need the strip between inputText and buttonCol
        // The parent layout is GridLayout(2, false) with inputText spanning left and buttonCol right
        // Add the strip spanning both columns at the bottom
        attachmentStrip = new Composite(this, SWT.NONE);
        RowLayout stripLayout = new RowLayout(SWT.HORIZONTAL);
        stripLayout.spacing = 4;
        stripLayout.marginHeight = 2;
        stripLayout.marginWidth = 4;
        stripLayout.wrap = true;
        attachmentStrip.setLayout(stripLayout);
        GridData stripData = new GridData(SWT.FILL, SWT.TOP, true, false);
        stripData.horizontalSpan = 2;
        attachmentStrip.setLayoutData(stripData);
        attachmentStrip.setVisible(false);
        ((GridData) attachmentStrip.getLayoutData()).exclude = true;
    }

    private void onAddFile() {
        FileDialog fd = new FileDialog(getShell(), SWT.OPEN | SWT.MULTI);
        fd.setText("Add files");
        if (fd.open() == null) return;

        String filterPath = fd.getFilterPath();
        for (String name : fd.getFileNames()) {
            Path path = Path.of(filterPath, name);
            if (!attachedFiles.contains(path)) {
                attachedFiles.add(path);
            }
        }
        refreshStrip();
    }

    private void refreshStrip() {
        // Dispose old chips
        for (Control c : attachmentStrip.getChildren()) {
            c.dispose();
        }

        for (Path path : attachedFiles) {
            Composite chip = new Composite(attachmentStrip, SWT.BORDER);
            GridLayout chipLayout = new GridLayout(2, false);
            chipLayout.marginWidth = 4;
            chipLayout.marginHeight = 1;
            chipLayout.horizontalSpacing = 4;
            chip.setLayout(chipLayout);

            Label nameLabel = new Label(chip, SWT.NONE);
            nameLabel.setText(path.getFileName().toString());

            Label removeLabel = new Label(chip, SWT.NONE);
            removeLabel.setText("\u00d7");
            removeLabel.setCursor(getDisplay().getSystemCursor(SWT.CURSOR_HAND));
            removeLabel.addListener(SWT.MouseDown, e -> {
                attachedFiles.remove(path);
                refreshStrip();
            });
        }

        boolean hasFiles = !attachedFiles.isEmpty();
        attachmentStrip.setVisible(hasFiles);
        ((GridData) attachmentStrip.getLayoutData()).exclude = !hasFiles;
        attachmentStrip.requestLayout();
        requestLayout();
    }

    public List<Path> getAttachedFiles() {
        return new ArrayList<>(attachedFiles);
    }

    /** Restore an unsent draft, including file chips, in clients that persist attachments. */
    public void setAttachedFiles(List<Path> paths) {
        attachedFiles.clear();
        for (Path path : paths) if (!attachedFiles.contains(path)) attachedFiles.add(path);
        refreshStrip();
    }

    public void clearAttachments() {
        attachedFiles.clear();
        refreshStrip();
    }

    @Override
    public void clearAndFocus() {
        super.clearAndFocus();
        clearAttachments();
    }

    @Override
    protected void disposeIcons() {
        super.disposeIcons();
        if (attachIcon != null && !attachIcon.isDisposed()) attachIcon.dispose();
    }
}
