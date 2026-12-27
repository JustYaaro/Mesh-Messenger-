# WhatsApp iOS recon (clean-room, public sources only)

Reference studied for UX patterns only. No WhatsApp logo, code, icons,
illustrations, wallpaper artwork or copy are used in Mesh Messenger;
Mesh keeps its own logo, name, mesh-node wallpaper motif and credit.

## Screen inventory mapped to Mesh
- Chats: large title, search pill, filter chips (All/Unread/Groups),
  flat full-width rows, 52dp avatar, name/time, preview, green unread badge.
- Chat: header avatar/name/status, beige patterned wallpaper,
  white incoming / light-green outgoing bubbles (dark: #1F2C34 / #005C4B),
  small tail radius, date chip, composer pill + green mic/send circle,
  attach sheet with circular colored tiles.
- Profile/You + Settings: grouped cards on pale grouped background,
  green switches, profile header card.
- Nearby (Mesh-only, no WhatsApp equivalent): same palette/cards/radar
  recolored to teal-green.
- Welcome/QR: same accent tokens.

## Design tokens
Light: bg #FFFFFF, grouped #F0F2F5, label #111B21, secondary #667781,
accent #008069, bright green #25D366, wallpaper #ECE5DD,
bubble out #D9FDD3, bubble in #FFFFFF, read tick #53BDEB.
Dark: bg #0B141A, surface #1F2C34, label #E9EDEF, secondary #8696A0,
accent #00A884, bubble out #005C4B, bubble in #1F2C34.
Type: 34sp large titles, 17sp rows, 15sp previews, 16sp bubbles.
Radius: bubbles 9dp/2dp tail, cards 12dp, chips/search pill.
