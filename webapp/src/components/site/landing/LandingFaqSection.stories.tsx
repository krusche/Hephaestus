import { expect } from "storybook/test";
import preview from "#.storybook/preview";
import { LandingFaqSection } from "./LandingFaqSection";

const meta = preview.meta({
	component: LandingFaqSection,
	parameters: { layout: "padded" },
	tags: ["autodocs"],
});

export const Default = meta.story({
	play: async ({ canvas, userEvent }) => {
		await userEvent.click(canvas.getByRole("button", { name: "Where does feedback appear?" }));
		await expect(
			canvas.getByText(
				/A copy can appear on the work if a workspace admin turns on Post on the work\./u,
			),
		).toBeVisible();
	},
});
