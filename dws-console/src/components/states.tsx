import { Inbox } from "lucide-react";
import type { ComponentPropsWithoutRef, ReactNode } from "react";

/** The four render states each list/detail screen can demonstrate. */
export type ViewState = "data" | "loading" | "empty" | "error";
export const VIEW_STATES: ViewState[] = ["data", "loading", "empty", "error"];

/** Soft-circle empty state, shared across zero-workflow / zero-instance / zero-task views. */
export function EmptyState({
	title,
	children,
}: {
	title: string;
	children?: ReactNode;
}) {
	return (
		<div className="empty">
			<span className="empty-mark">
				<Inbox />
			</span>
			<h3>{title}</h3>
			{children && <p>{children}</p>}
		</div>
	);
}

/**
 * Shown in place of a screen's data while the operator is signed out.
 *
 * Every admin query is disabled until there is a logged-in user, and a
 * disabled query stays pending, so without this the screen would sit on its
 * loading skeletons with no hint that signing in is what it waits for. Login
 * stays manual (auth roadmap Phase 1): this only offers the same action as the
 * topbar's Sign in button.
 */
export function SignedOutState({
	subject,
	onSignIn,
}: {
	subject: string;
	onSignIn: () => void;
}) {
	return (
		<EmptyState title="Sign in to continue">
			<span style={{ display: "block" }}>
				Sign in to load {subject} from <code>dws-admin</code>.
			</span>
			<button
				type="button"
				className="btn-sm primary"
				onClick={onSignIn}
				style={{ marginTop: 12 }}
			>
				Sign in
			</button>
		</EmptyState>
	);
}

/**
 * Shown in place of a screen's data when the identity provider could not be
 * initialized: no token can be obtained, so the admin queries never run.
 */
export function AuthUnavailableState({ subject }: { subject: string }) {
	return (
		<Banner variant="warn" role="status">
			Authentication unavailable — the configured identity provider could not be
			initialized, so {subject} cannot be loaded from <code>dws-admin</code>.
		</Banner>
	);
}

/**
 * Inline banner shown above a table or below a form.
 *
 * Defaults to the error skin (400 bad filter / limit); `warn` and `success`
 * carry their own tint so an operator can tell the three outcomes apart at a
 * glance.
 */
export function Banner({
	variant = "error",
	children,
	action,
	...rest
}: {
	variant?: "error" | "warn" | "success";
	children: ReactNode;
	action?: ReactNode;
} & Omit<ComponentPropsWithoutRef<"div">, "children">) {
	return (
		<div
			className={`banner${variant === "error" ? "" : ` ${variant}`}`}
			{...rest}
		>
			<span>{children}</span>
			{action && <span className="banner-action">{action}</span>}
		</div>
	);
}

/**
 * Demo-only control: lets a reviewer flip a screen between its data / loading /
 * empty / error states. In the live console these states are driven by
 * TanStack Query (isPending / empty result / error), not a manual toggle.
 */
export function StateSwitch({
	value,
	onChange,
}: {
	value: ViewState;
	onChange: (s: ViewState) => void;
}) {
	return (
		<div className="filters" style={{ gap: 4 }}>
			<span className="muted" style={{ fontSize: 11, marginRight: 2 }}>
				state:
			</span>
			{VIEW_STATES.map((s) => (
				<button
					key={s}
					type="button"
					className={`fchip${value === s ? " active" : ""}`}
					style={{ fontSize: 11, padding: "4px 10px" }}
					onClick={() => onChange(s)}
				>
					{s}
				</button>
			))}
		</div>
	);
}
