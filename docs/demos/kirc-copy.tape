Output docs/images/kirc-copy.gif

Set Shell "bash"
Set FontSize 14
Set Width 1200
Set Height 520
Set Padding 16
Set Theme "Catppuccin Mocha"
Set WindowBar Colorful
Set BorderRadius 8
Set TypingSpeed 45ms
Set Framerate 20

Type "kirc copy nginx:1.27 oci:./nginx-layout"
Sleep 400ms
Enter

Wait+Screen@60s /pulled/
Sleep 2.5s

Hide
Type "rm -rf ./nginx-layout"
Enter
Sleep 300ms
Show
