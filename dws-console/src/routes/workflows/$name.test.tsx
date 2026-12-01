// @vitest-environment jsdom
/**
 * Auth-state rendering for the workflow detail screen. The detail query is
 * disabled until the operator signs in, and a disabled query stays pending,
 * so the screen must say why it has no data instead of showing skeletons
 * forever.
 */

import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import type { ComponentType, ReactNode } from "react";
import { afterEach, beforeAll, describe, expect, it, vi } from "vitest";

const { useAuthMock } = vi.hoisted(() => ({ useAuthMock: vi.fn() }));

// Partial: the code-split page is wrapped in the real `lazyRouteComponent`.
vi.mock("@tanstack/react-router", async (importOriginal) => ({
	...(await importOriginal<typeof import("@tanstack/react-router")>()),
	createFileRoute: () => (options: unknown) => ({
		options,
		useParams: () => ({ name: "order-flow" }),
	}),
	Link: ({ children }: { children: ReactNode }) => <a href="/">{children}</a>,
}));
vi.mock("#/components/app-layout", () => ({
	AppLayout: ({ children }: { children: ReactNode }) => <div>{children}</div>,
}));
vi.mock("#/components/definition-graph", () => ({
	DefinitionGraph: () => null,
}));
vi.mock("#/lib/oidc", () => ({ useAuth: useAuthMock }));
vi.mock("#/lib/admin-hooks", () => ({
	// What a disabled query reports: pending, never resolving.
	useWorkflowDetail: () => ({
		data: undefined,
		isPending: true,
		error: null,
		refetch: vi.fn(),
	}),
}));

import { Route } from "./$name";

const WorkflowDetail = Route.options.component as ComponentType;

// The router plugin code-splits the page into a lazy component that suspends
// on first render; load it up front so each test renders synchronously.
beforeAll(async () => {
	await Route.options.component?.preload?.();
});

afterEach(() => {
	cleanup();
	useAuthMock.mockReset();
});

describe("WorkflowDetail auth states", () => {
	it("offers sign-in instead of skeletons while signed out", () => {
		const signIn = vi.fn();
		useAuthMock.mockReturnValue({ status: "signed-out", signIn });

		const { container } = render(<WorkflowDetail />);

		expect(screen.getByText("Sign in to continue")).toBeTruthy();
		expect(container.textContent).toContain("order-flow");
		expect(container.querySelector(".skel")).toBeNull();
		fireEvent.click(screen.getByRole("button", { name: "Sign in" }));
		expect(signIn).toHaveBeenCalledOnce();
	});

	it("reports authentication as unavailable when the IdP failed to start", () => {
		useAuthMock.mockReturnValue({ status: "unavailable" });

		const { container } = render(<WorkflowDetail />);

		expect(screen.getByRole("status").textContent).toContain(
			"Authentication unavailable",
		);
		expect(container.querySelector(".skel")).toBeNull();
	});

	it("keeps the skeletons while auth is still initializing", () => {
		useAuthMock.mockReturnValue({ status: "initializing" });

		const { container } = render(<WorkflowDetail />);

		expect(container.querySelector(".skel")).not.toBeNull();
		expect(screen.queryByText("Sign in to continue")).toBeNull();
	});
});
