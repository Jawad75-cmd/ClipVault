> Historical development notes retained for context; these are not the current release instructions.

# Android Notes

## Manage Devices · Sync content

Windows reference version **2.42**.

### Section and tile layout

- Put a clearly readable, bold **Sync content** heading above the existing short description. The heading should be visually larger than both the description and the tile labels. Windows uses a 16-unit bold heading and an 11-unit description as a reference for the hierarchy.
- Show **Text**, **Pictures**, and **Files** as three equal-width tiles in one row. Use the existing theme's rounded corners, spacing, and selected colors.
- Make the tiles slightly more compact while keeping the entire tile tappable. Windows uses a 78-unit tile height, a 26 × 26 content icon, and a 16 × 16 circular state indicator. On Android, use these as proportions. The larger icon is about one third of the tile height, while the smaller state indicator stays visually separate from the icon and label.
- Center each content icon horizontally and vertically in its tile. Use the corresponding text-lines, picture, or document icon. Keep the icon centered when the label length changes.
- Put the label near the bottom of the tile, centered horizontally on its own. The label stays inside the tile. Leave some bottom padding so the label does not touch the border.
- Put a small circular selection indicator in the top trailing corner of each tile, with equal top and side insets. It appears on the right in English and on the left in Arabic. Keep the indicator separate from the label so the label remains centered.
- Check the layout with both English and Arabic labels, including on narrow screens and with increased text size. Keep the icon, checkbox, and label clear and inside the tile.

### Interaction and states

- Make the whole tile tappable. Each tile represents one independent automatic sync preference and exposes its own accessible checked state.
- Use a subtle hover or press treatment. In the checked state, use the theme accent for the outline and circular indicator fill, a contrasting checkmark, and the selected tile background. Animate the fill and checkmark in and out. The unchecked indicator is a subtle hollow ring. Keep the label readable during transitions.
- On devices with a hardware keyboard, show visible focus during keyboard navigation. A pointer click or tap should leave only the normal checked styling.
- Applying a synced preference from a trusted device should update its tile directly. Keep the other content types independent. Remote Text enablement applies without an extra prompt on the receiving device. Applying a remote preference should not create another local edit.
