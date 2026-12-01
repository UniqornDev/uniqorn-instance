import { Page, Node, Ajax, Translator, Notify, Modal } from 'core';
import { css, safeHtml } from 'core';
import { startLink } from '../signin.js';
css('me');

class AccountPage extends Page
{
	async show()
	{
		this.dom.classList.add('me');
		document.body.querySelectorAll('nav li').forEach(e => { e.classList.remove('selected'); });

		this.init();
	}

	async hide()
	{
		while(this.dom.firstChild) this.dom.firstChild.remove();
	}

	init()
	{
		var self = this;
		while(this.dom.firstChild) this.dom.firstChild.remove();

		this.dom.append(
			Node.div({className: 'action'},
			[
				Node.button({className: 'raised', click: (e) => { e.preventDefault(); self.logout(); }}, [
					Node.span({className: 'icon'}, 'logout'),
					Node.span(Translator.get('me.logout'))])
			]),
			Node.section({id: "user_info", classList: 'wait'}),
			Node.section({id: "link_info", classList: 'wait'}),
			Node.section({id: "token_info", classList: 'wait'})
		);

		this.refresh();
		this.initToken();
	}

	me(fresh)
	{
		if( fresh || !this.user )
		{
			var user = Ajax.get("/api/security/me").then((result) => result.response);
			this.user = user;
			// a rejected fetch is not kept: the next read fetches again
			user.catch(() => { if( this.user === user ) this.user = null; });
		}
		return this.user;
	}

	refresh()
	{
		// the user is fetched once for the sections that show it, and a failure is reported once
		var user = this.me(true);
		user.catch((error) =>
		{
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('fetch.error'));
		});
		this.initInfo(user);
		this.initLinks(user);
	}

	initInfo(user)
	{
		var self = this;
		var section = this.dom.querySelector('#user_info');
		while(section.firstChild) section.firstChild.remove();
		section.classList.add('wait');

		user.then((user) =>
		{
			section.append(
				Node.h2(Translator.get('me.info')),
				Node.div(Node.div({className: 'detail'}, [
					Node.p([
						Node.span({className: 'title'}, Translator.get('me.info.login')),
						Node.span({className: 'value'}, safeHtml(user.login))
					]),
					Node.p([
						Node.span({className: 'title'}, Translator.get('me.info.name')),
						Node.span({className: 'text'}, safeHtml(user.name))
					]),
					Node.p([
						Node.span({className: 'title'}, Translator.get('me.info.mfa')),
						Node.span({className: 'text'}, Translator.get(!!user.mfa ? 'yes' : 'no'))
					]),
					Node.p([
						Node.span({className: 'title'}, Translator.get('me.info.level')),
						Node.span({className: 'value'},
							user.roles.find(r => r.id == '22200000-2200000000000000') ? Translator.get('me.level.contributor') :
							user.roles.find(r => r.id == '22200000-2100000000000000') ? Translator.get('me.level.manager') :
							Translator.get('me.level.other'))
					])
				])),
				Node.div({className: 'action'},
				[
					Node.button({className: 'raised', click: (e) => { e.preventDefault(); self.reset_mfa(); }}, [
						Node.span({className: 'icon'}, 'fingerprint'),
						Node.span(Translator.get('me.reset_mfa'))]),
					Node.button({className: 'raised', click: (e) => { e.preventDefault(); self.reset_password(); }}, [
						Node.span({className: 'icon'}, 'key'),
						Node.span(Translator.get('me.reset_password'))])
				])
			);
			section.classList.remove('wait');
		}, () => { section.classList.remove('wait'); }); // the user fetch failure is reported by the caller
	}

	initLinks(user)
	{
		var self = this;
		var section = this.dom.querySelector('#link_info');
		while(section.firstChild) section.firstChild.remove();
		section.classList.add('wait');

		var providers = Promise.all([Ajax.get("/oidc/providers"), Ajax.get("/oidc/local")]);
		providers.catch((error) =>
		{
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('fetch.error'));
		});

		Promise.all([user, providers]).then(([user, [available, local]]) =>
		{
			var linked = user.providers;
			// the provider this panel signs in with is its front door: it is neither unlinked nor linked from here
			var panel = local.response.id;
			// the listed providers are the active ones: only the external sign-ins can be linked, once
			var linkable = available.response.filter(p => p.type == 'oidc' && !!p.login_redirect && p.id != panel && !linked.find(l => l.id == p.id));

			section.append(
				Node.h2(Translator.get('me.links')),
				Node.p(Translator.get('me.links.explain')),
				Node.div(Node.div({className: 'detail'}, linked.map(p =>
					Node.p([
						Node.span({className: 'title'}, safeHtml(p.name)),
						Node.span({className: 'value'}, [
							Node.span({className: 'tag'},
								p.type == 'local' ? Translator.get('me.link.type.local') :
								p.type == 'oidc' ? Translator.get('me.link.type.oidc') :
								Translator.get('me.link.type.other')),
							p.type != 'oidc' ? null :
							p.id == panel ? Node.span({className: 'validity'}, Translator.get('me.link.panel')) :
							[
								Node.button({className: 'raised', disabled: linked.length < 2, click: (e) => { e.preventDefault(); self.unlink(p); }}, [
									Node.span({className: 'icon'}, 'link_off'),
									Node.span(Translator.get('me.unlink'))]),
								linked.length < 2 ? Node.span({className: 'validity'}, Translator.get('me.link.only')) : null
							]
						])
					]))
				)),
				Node.div({className: 'action'}, linkable.map(p =>
					Node.button({className: 'raised', click: (e) => { e.preventDefault(); self.link(p); }}, [
						Node.span({className: 'icon'}, 'add_link'),
						Node.span(Translator.get('me.link.add', safeHtml(p.name)))])
				))
			);
			section.classList.remove('wait');
		}, () => { section.classList.remove('wait'); }); // each fetch failure is reported once, where it is made
	}

	link(provider)
	{
		var section = this.dom.querySelector('#link_info');
		section.classList.add('wait');

		Ajax.post('/api/security/me/link', {data: {provider: provider.id}}).then((result) =>
		{
			// the same sign-in as the login page, bound to this session by the ticket: it comes back to this page
			startLink(provider.login_redirect, result.response.ticket);
		}, (error) =>
		{
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('me.link.error'));
			section.classList.remove('wait');
		});
	}

	unlink(provider)
	{
		var self = this;
		var section = this.dom.querySelector('#link_info');

		Modal.confirm(Translator.get('me.unlink.confirm', safeHtml(provider.name)), [Translator.get('me.unlink'), Translator.get('cancel')]).then(index =>
		{
			if( index > 0 ) return;
			section.classList.add('wait');
			Ajax.delete('/api/security/me/link', {data: {provider: provider.id}}).then(() =>
			{
				Notify.success(Translator.get('me.unlink.success'));
				self.refresh();
			}, (error) =>
			{
				if( error.response && error.response.error && error.response.error.message )
					Notify.error(safeHtml(error.response.error.message));
				else
					Notify.error(Translator.get('me.unlink.error'));
				section.classList.remove('wait');
			});
		}, () => {});
	}

	initToken()
	{
		var self = this;
		var section = this.dom.querySelector('#token_info');
		while(section.firstChild) section.firstChild.remove();
		section.classList.add('wait');

		Ajax.get("/api/security/me/token").then((result) =>
		{
			var tokens = result.response;

			// filter tokens
			tokens.forEach(t =>
			{
				var target = ["signin", "topic", "http"];
				for( var s of target )
				{
					var i = t.scopes.indexOf(s);
					if( i > -1 ) t.scopes.splice(i, 1);
				}
			});
			tokens = tokens.filter(t => t.scopes.length > 0);

			section.append(
				Node.h2(Translator.get('me.tokens')),
				Node.p(Translator.get('me.tokens.explain')),
				Node.div(Node.div({className: 'detail'}, tokens.map(t =>
					Node.p([
						Node.span({className: 'title'}, safeHtml(t.value.substring(0, 10) + '...')),
						Node.span({className: 'value', dataset: {value: t.value}}, [
							t.scopes.map(s => Node.span({className: 'tag'}, safeHtml(s))),
							Node.span({className: 'icon', dataset: {tooltip: Translator.get('me.token.copy'), value: t.value}, click: function()
							{
								navigator.clipboard.writeText(this.parentNode.dataset.value);
								Notify.success(Translator.get('me.token.copied'));
							}}, 'content_copy'),
							Node.span({className: 'icon', dataset: {tooltip: Translator.get('me.token.rotate')}, click: function()
							{
								self.rotateToken(this.parentNode.dataset.value);
							}}, 'autorenew'),
							Node.span({className: 'icon', dataset: {tooltip: Translator.get('me.token.remove')}, click: function()
							{
								self.removeToken(this.parentNode.dataset.value);
							}}, 'clear'),
						]),
						Node.span({className: 'validity'}, 
							t.validity <= 0 ? Translator.get('me.token.permanent') :
							Translator.get('me.token.validuntil', new Date(t.epoch + t.validity).toLocaleString([], {dateStyle: 'medium', timeStyle: 'medium'})))
					]))
				)),
				Node.div({className: 'action'},
				[
					Node.button({className: 'raised', click: (e) => { e.preventDefault(); self.createToken(); }}, [
						Node.span({className: 'icon'}, 'security'),
						Node.span(Translator.get('me.token.create'))])
				])
			);
			section.classList.remove('wait');
		}, (error) =>
		{
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('fetch.error'));
			section.classList.remove('wait');
		});
	}

	logout()
	{
		Ajax.post("/api/security/logout").then((result) =>
		{
			localStorage.removeItem('utoken');
			location.reload(true);
		}, (error) =>
		{
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('fetch.error'));
		});
	}

	reset_mfa()
	{
		var self = this;
		// one dialog at a time: a click while it is open, or opening, does nothing
		if( self.mfaDialog ) return;
		self.mfaDialog = true;
		var closed = () => { self.mfaDialog = false; };

		// fetched again on open: a factor may have been enrolled elsewhere meanwhile
		self.me(true).then((user) =>
		{
			var factors = user.factors || [];
			if( factors.length == 0 )
			{
				closed();
				Notify.info(Translator.get('me.mfa.none'));
				return;
			}

			var factorSelect = factors.length < 2 ? null : Node.select({name: 'factor'}, factors.map(f =>
				Node.option({value: f.id}, safeHtml(f.name || f.type))));
			var mfaInput = Node.input({type: 'text', name: 'mfa', placeholder: Translator.get('me.mfa.code'), autocomplete: 'one-time-code'});
			Modal.confirm([
				Node.h2(Translator.get('me.mfa.title')),
				Node.p(Translator.get('me.mfa.confirm')),
				factorSelect,
				mfaInput
			], [Translator.get('reset'), Translator.get('cancel')]).then(index =>
			{
				if( index > 0 ) return;
				var factor = factorSelect ? factorSelect.value : factors[0].id;
				// the dialog guard is freed once the removal answers: a click meanwhile would list the factors it removes
				return Ajax.delete('/api/contributor/self/mfa', {data: {factor: factor, mfa: JSON.stringify({code: mfaInput.value})}}).then(() =>
				{
					Notify.success(Translator.get('me.mfa.success'));
					self.refresh();
				}, (error) =>
				{
					if( error.response && error.response.error && error.response.error.message )
						Notify.error(safeHtml(error.response.error.message));
					else
						Notify.error(Translator.get('me.mfa.error'));
				});
			}, () => {}).then(closed);
		}, (error) =>
		{
			closed();
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('fetch.error'));
		});
	}

	reset_password()
	{
		var self = this;
		// one dialog at a time: a click while it is open, or opening, does nothing
		if( self.passwordDialog ) return;
		self.passwordDialog = true;
		var closed = () => { self.passwordDialog = false; };

		// fetched again on open: a factor may have been enrolled elsewhere meanwhile
		self.me(true).then((user) =>
		{
			self.password_dialog(!!user.mfa).then(closed, closed);
		}, (error) =>
		{
			closed();
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('fetch.error'));
		});
	}

	password_dialog(mfa)
	{
		var self = this;
		var m = Modal.custom([
			Node.h2(Translator.get('me.password.title')),
			Node.p(Translator.get('me.password.confirm')),
			Node.form(
			[
				Node.input({name: 'current', type: 'password', placeholder: Translator.get('me.password.current')}),
				Node.input({name: 'first', type: 'password', placeholder: Translator.get('me.password.first')}),
				Node.input({name: 'second', type: 'password', placeholder: Translator.get('me.password.second')}),
				mfa ? Node.input({name: 'mfa', type: 'text', autocomplete: 'one-time-code', placeholder: Translator.get('me.password.mfa')}) : null
			]),
			Node.div({className: 'action'},
			[
				Node.button({click: function(e)
				{
					e.preventDefault();
					let form = m.dom.querySelector('form');

					if( !form.elements['current'].value )
				{
					Notify.warning(Translator.get('me.password.current.empty'));
					return;
				}

				if( !form.elements['first'].value )
					{
						Notify.warning(Translator.get('me.password.empty'));
						return;
					}

					if( form.elements['first'].value.length < 10 )
					{
						Notify.warning(Translator.get('me.password.short'));
						return;
					}

					if( form.elements['first'].value != form.elements['second'].value )
					{
						Notify.warning(Translator.get('me.password.mismatch'));
						return;
					}

					var data = {current_password: form.elements['current'].value, password: form.elements['first'].value};
					if( mfa )
					{
						if( !form.elements['mfa'].value )
						{
							Notify.warning(Translator.get('me.password.mfa.empty'));
							return;
						}
						data.mfa = JSON.stringify({code: form.elements['mfa'].value});
					}

					m.dom.classList.add('wait');
					Ajax.patch('/api/contributor/self', {data: data}).then(() =>
					{
						m.ok();
						Notify.success(Translator.get('me.password.success'));
						localStorage.removeItem('utoken');
						location.reload(true);
					}, (error) =>
					{
						if( error.response && error.response.error && error.response.error.message )
							Notify.error(safeHtml(error.response.error.message));
						else
							Notify.error(Translator.get('me.password.error'));
						m.dom.classList.remove('wait');
					});
				}}, Translator.get('save')),
				Node.button({click: function(e) { e.preventDefault(); m.ok(); }}, Translator.get('cancel')),
			])
		], true);
		return m;
	}

	rotateToken(value)
	{
		var self = this;
		var section = this.dom.querySelector('#token_info');

		// one dialog at a time: a click while it is open, or opening, does nothing
		if( self.tokenDialog ) return;
		self.tokenDialog = true;
		var closed = () => { self.tokenDialog = false; };

		// fetched again: a factor may have been enrolled elsewhere meanwhile, and a user with one gives its proof
		self.me(true).then((user) =>
		{
			var proof = !user.mfa ? Promise.resolve(null) : Modal.prompt(
				Node.h2(Translator.get('me.token.rotate')),
				Node.form({className: 'labeled'}, [
					Node.label(Translator.get('me.token.mfa')),
					Node.input({type: 'text', name: 'mfa', autocomplete: 'one-time-code'})
				])
			).then(form => form.mfa.value);

			proof.then((code) =>
			{
				closed();
				if( code === '' )
				{
					Notify.warning(Translator.get('me.token.mfa.empty'));
					return;
				}
				var data = {token: value};
				if( code !== null ) data.mfa = JSON.stringify({code: code});
				section.classList.add('wait');
				Ajax.patch('/api/security/me/token', {data: data}).then(() =>
				{
					Notify.success(Translator.get('me.token.rotate.success'));
					self.initToken();
				}, (error) =>
				{
					if( error.response && error.response.error && error.response.error.message )
						Notify.error(safeHtml(error.response.error.message));
					else
						Notify.error(Translator.get('me.token.rotate.error'));
					section.classList.remove('wait');
				});
			}, closed);
		}, (error) =>
		{
			closed();
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('fetch.error'));
		});
	}

	removeToken(value)
	{
		var self = this;
		var section = this.dom.querySelector('#token_info');
		section.classList.add('wait');

		Ajax.delete('/api/security/me/token', {data: {token: value}}).then(() =>
		{
			Notify.success(Translator.get('me.token.delete.success'));
			self.initToken();
		}, (error) =>
		{
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('me.token.delete.error'));
			section.classList.remove('wait');
		});
	}

	createToken()
	{
		var self = this;
		var section = this.dom.querySelector('#token_info');

		// one dialog at a time: a click while it is open, or opening, does nothing
		if( self.tokenDialog ) return;
		self.tokenDialog = true;
		var closed = () => { self.tokenDialog = false; };

		// fetched again: a factor may have been enrolled elsewhere meanwhile, and a user with one gives its proof
		self.me(true).then((user) =>
		{
			Modal.prompt(
				Node.h2(Translator.get('me.token.create')),
				Node.form({className: 'labeled'}, [
					Node.label(Translator.get('me.token.scope')),
					Node.select({name: 'scope'}, [
						Node.option({value: 'git'}, "git"),
						Node.option({value: 'api'}, "api"),
						Node.option({value: 'mcp'}, "mcp"),
					]),
					Node.label(Translator.get('me.token.validity')),
					Node.input({type: 'number', name: 'validity', min: 0, max: 8760, step: 24, value: 1}),
					user.mfa ? Node.label(Translator.get('me.token.mfa')) : null,
					user.mfa ? Node.input({type: 'text', name: 'mfa', autocomplete: 'one-time-code'}) : null
				])
			).then(form =>
			{
				closed();
				if( user.mfa && !form.mfa.value )
				{
					Notify.warning(Translator.get('me.token.mfa.empty'));
					return;
				}
				var data = {validity: parseInt(form.validity.value)*3600000, scopes: JSON.stringify(['topic', 'http', form.scope.value])};
				if( user.mfa ) data.mfa = JSON.stringify({code: form.mfa.value});
				section.classList.add('wait');
				Ajax.post('/api/security/me/token', {data: data}).then(() =>
				{
					Notify.success(Translator.get('me.token.create.success'));
					self.initToken();
				}, (error) =>
				{
					if( error.response && error.response.error && error.response.error.message )
						Notify.error(safeHtml(error.response.error.message));
					else
						Notify.error(Translator.get('me.token.create.error'));
					section.classList.remove('wait');
				});
			}, closed);
		}, (error) =>
		{
			closed();
			if( error.response && error.response.error && error.response.error.message )
				Notify.error(safeHtml(error.response.error.message));
			else
				Notify.error(Translator.get('fetch.error'));
		});
	}
}

const page = new AccountPage();
export { page as default };
