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

Type "kirc dive postgres:17"
Sleep 400ms
Enter

# Wait for the TUI to finish fetching & analyzing layers
Wait+Screen@60s /Image Details/
Sleep 1.5s

# Step through layers on the left-hand pane
Up 3
Sleep 700ms
Up 4
Sleep 800ms

# Resize panels using ] and [
Type "]]]"
Sleep 900ms
Type "[[["
Sleep 800ms

# Toggle Layer Changes view on the selected layer
Type "a"
Sleep 1.4s

# Switch back to Aggregated view, focus Files pane, and filter for "postgres"
Type "a"
Sleep 700ms
Tab
Sleep 500ms
Type "/"
Sleep 300ms
Type "postgres"
Sleep 400ms
Enter
Sleep 1.6s

# Sort matching files by size descending
Type "s"
Sleep 1.5s

# Quit cleanly
Type "q"
Sleep 400ms
