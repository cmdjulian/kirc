# Reproducible VHS tape for the hero `kirc dive` demo.
# Run via ./docs/demos/record.sh (or `vhs docs/demos/kirc-dive.tape` with kirc in PATH).

Output docs/images/kirc-dive.gif

Set Shell "bash"
Set FontSize 14
Set Width 1280
Set Height 720
Set Padding 16
Set Theme "Catppuccin Mocha"
Set WindowBar Colorful
Set BorderRadius 8
Set TypingSpeed 45ms
Set Framerate 20

Type "kirc dive nginx:1.27"
Sleep 400ms
Enter

# Wait for the TUI to finish fetching & analyzing layers
Wait+Screen@30s /Image Details/
Sleep 1.5s

# Step through layers to show per-layer file tree diffs (land on #1 which has nginx)
Up 2
Sleep 700ms
Up 3
Sleep 800ms

# Switch to Layer Changes view on layer #1 (42.1 MiB app layer)
Type "a"
Sleep 1.4s

# Switch back to Aggregated view, focus Files pane, and filter for "nginx"
Type "a"
Sleep 800ms
Tab
Sleep 500ms
Type "/"
Sleep 300ms
Type "nginx"
Sleep 400ms
Enter
Sleep 1.8s

# Sort by size descending
Type "s"
Sleep 1.5s

# Quit cleanly
Type "q"
Sleep 400ms
